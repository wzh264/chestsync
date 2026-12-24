package com.chestsync.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.chestsync.ChestSyncMod;
import com.chestsync.mixin.CompoundContainerAccessor;
import com.chestsync.network.ContainerSyncPayload;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Tracks which players have opened which container and pushes content changes only to those players.
 *
 * <p>Subscriptions are persisted to {@code <world>/chestsync/subscriptions.json}, so players do not
 * have to reopen containers after a client or server restart. The current content snapshot is not
 * persisted; it is rebuilt from the live block entity and sent to players when they join again.</p>
 */
public final class SubscriptionManager {
	private static final int VALIDATION_INTERVAL_TICKS = 20;
	private static final int CLEANUP_INTERVAL_TICKS = 6000;
	private static final long SUBSCRIPTION_TIMEOUT_MILLIS = 15L * 24L * 60L * 60L * 1000L;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String DATA_DIRECTORY = "chestsync";
	private static final String DATA_FILE = "subscriptions.json";

	private enum SnapshotStatus {
		OK,
		UNLOADED,
		INVALID
	}

	private record Snapshot(SnapshotStatus status, List<ItemStack> items) {
	}

	private record RootKey(ResourceKey<Level> dimension, BlockPos root) {
	}

	private record PartKey(ResourceKey<Level> dimension, BlockPos pos) {
	}

	private static final class Subscription {
		final ResourceKey<Level> dimension;
		final BlockPos root;
		final Identifier containerBlock;
		final List<BlockPos> positions;
		final Set<UUID> players = new HashSet<>();
		final Set<UUID> pendingResync = new HashSet<>();
		long lastOpenedAt;
		List<ItemStack> lastSent;

		Subscription(ResourceKey<Level> dimension, BlockPos root, Identifier containerBlock, List<BlockPos> positions) {
			this.dimension = dimension;
			this.root = root;
			this.containerBlock = containerBlock;
			this.positions = positions;
		}
	}

	private static final Map<RootKey, Subscription> SUBSCRIPTIONS = new HashMap<>();
	private static final Map<PartKey, RootKey> PART_INDEX = new HashMap<>();
	private static final Set<RootKey> DIRTY = new HashSet<>();
	private static final Snapshot UNLOADED = new Snapshot(SnapshotStatus.UNLOADED, List.of());
	private static final Snapshot INVALID = new Snapshot(SnapshotStatus.INVALID, List.of());
	private static int tickCounter;
	private static int cleanupCounter = CLEANUP_INTERVAL_TICKS;

	private static Path dataFile;
	private static boolean loaded;
	private static MinecraftServer loadedServer;

	private SubscriptionManager() {
	}

	/**
	 * Called server-side after a player successfully opened a container menu.
	 */
	public static void onMenuOpened(ServerPlayer player, AbstractContainerMenu menu) {
		ServerLevel level = player.level();
		MinecraftServer server = level.getServer();
		ensureLoaded(server);

		// Preserve the order in which the container slots are laid out, so the item list
		// matches what ChestTracker itself records from the open menu.
		Set<BlockPos> collected = new LinkedHashSet<>();
		for (Slot slot : menu.slots) {
			collectContainerPositions(slot.container, collected);
		}
		if (collected.isEmpty()) {
			return;
		}

		List<BlockPos> positions = new ArrayList<>(collected);
		BlockPos root = positions.stream()
				.min(Comparator.comparingLong(BlockPos::asLong))
				.orElseThrow();

		Identifier blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(root).getBlock());
		if (blockId == null) {
			return;
		}

		RootKey key = new RootKey(level.dimension(), root);
		long now = System.currentTimeMillis();
		boolean changed = false;

		Subscription existing = SUBSCRIPTIONS.get(key);
		if (existing != null
				&& samePositions(existing.positions, positions)
				&& existing.containerBlock.equals(blockId)) {
			// Reset the deletion countdown for this container when any player opens it.
			existing.lastOpenedAt = now;
			changed = true;
		}

		if (!ServerPlayNetworking.canSend(player, ContainerSyncPayload.TYPE)) {
			if (changed) {
				saveToDisk();
			}
			return;
		}

		Snapshot snapshot = takeSnapshot(level, positions, blockId);
		if (snapshot.status() != SnapshotStatus.OK) {
			if (changed) {
				saveToDisk();
			}
			return;
		}

		// A different subscription already owns one of these positions (for example, a double chest
		// that used to be a single chest). Drop it; those players have to reopen the new container.
		for (BlockPos pos : positions) {
			RootKey other = PART_INDEX.get(new PartKey(level.dimension(), pos));
			if (other != null && !other.equals(key)) {
				removeSubscription(server, other, true);
				changed = true;
			}
		}

		existing = SUBSCRIPTIONS.get(key);
		if (existing != null
				&& (!samePositions(existing.positions, positions) || !existing.containerBlock.equals(blockId))) {
			removeSubscription(server, key, true);
			existing = null;
			changed = true;
		}

		if (existing == null) {
			existing = new Subscription(level.dimension(), root, blockId, positions);
			existing.lastOpenedAt = now;
			existing.lastSent = snapshot.items();
			SUBSCRIPTIONS.put(key, existing);
			for (BlockPos pos : positions) {
				PART_INDEX.put(new PartKey(level.dimension(), pos), key);
			}
			changed = true;
		} else {
			existing.lastOpenedAt = now;
			changed = true;
		}

		if (existing.players.add(player.getUUID())) {
			changed = true;
		}
		existing.pendingResync.remove(player.getUUID());
		if (existing.lastSent != null) {
			send(existing, player, existing.lastSent, false);
		}
		DIRTY.add(key);

		if (changed) {
			saveToDisk();
		}

		ChestSyncMod.LOGGER.debug("Subscribed {} to container {} at {} in {} ({} positions)",
				player.getScoreboardName(), blockId, root.toShortString(),
				level.dimension().identifier(), positions.size());
	}

	private static boolean samePositions(List<BlockPos> first, List<BlockPos> second) {
		return first.size() == second.size() && new HashSet<>(first).equals(new HashSet<>(second));
	}

	private static void collectContainerPositions(Container container, Set<BlockPos> positions) {
		if (container instanceof BlockEntity blockEntity) {
			positions.add(blockEntity.getBlockPos());
		} else if (container instanceof CompoundContainer compound) {
			CompoundContainerAccessor accessor = (CompoundContainerAccessor) compound;
			collectContainerPositions(accessor.chestsync$getFirst(), positions);
			collectContainerPositions(accessor.chestsync$getSecond(), positions);
		}
	}

	/**
	 * Called from the BlockEntity mixin when a block entity is marked dirty.
	 */
	public static void markDirty(ServerLevel level, BlockPos pos) {
		if (PART_INDEX.isEmpty()) {
			return;
		}
		RootKey key = PART_INDEX.get(new PartKey(level.dimension(), pos));
		if (key != null) {
			DIRTY.add(key);
		}
	}

	/**
	 * Called when a player joins so their existing persisted subscriptions are re-sent, even if
	 * the container contents did not change while they were offline.
	 */
	public static void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
		ensureLoaded(server);

		UUID uuid = player.getUUID();
		for (Map.Entry<RootKey, Subscription> entry : SUBSCRIPTIONS.entrySet()) {
			Subscription subscription = entry.getValue();
			if (subscription.players.contains(uuid)) {
				subscription.pendingResync.add(uuid);
				DIRTY.add(entry.getKey());
			}
		}
	}

	public static void tick(MinecraftServer server) {
		ensureLoaded(server);

		// Expire subscriptions even when nobody is online. The countdown is refreshed only
		// when a player actually opens the container.
		if (++cleanupCounter >= CLEANUP_INTERVAL_TICKS) {
			cleanupCounter = 0;
			cleanupExpired(server);
		}

		if (server.getPlayerList().getPlayers().isEmpty()) {
			DIRTY.clear();
			return;
		}
		if (SUBSCRIPTIONS.isEmpty()) {
			DIRTY.clear();
			return;
		}

		tickCounter++;

		if (!DIRTY.isEmpty()) {
			List<RootKey> keys = new ArrayList<>(DIRTY);
			DIRTY.clear();
			for (RootKey key : keys) {
				process(server, key);
			}
		}

		// Safety net for modded containers that mutate their slot list without calling setChanged,
		// for containers that were broken while we were not looking, and for subscriptions whose
		// chunks were not loaded when a player joined.
		if (tickCounter % VALIDATION_INTERVAL_TICKS == 0) {
			for (RootKey key : new ArrayList<>(SUBSCRIPTIONS.keySet())) {
				process(server, key);
			}
		}
	}

	private static void cleanupExpired(MinecraftServer server) {
		if (SUBSCRIPTIONS.isEmpty()) {
			return;
		}

		long now = System.currentTimeMillis();
		List<RootKey> expired = new ArrayList<>();
		for (Map.Entry<RootKey, Subscription> entry : SUBSCRIPTIONS.entrySet()) {
			if (now - entry.getValue().lastOpenedAt > SUBSCRIPTION_TIMEOUT_MILLIS) {
				expired.add(entry.getKey());
			}
		}
		if (expired.isEmpty()) {
			return;
		}

		// TTL cleanup only removes server-side subscriptions. It does not clear the
		// ChestTracker memory on the client; opening the container again re-subscribes it.
		for (RootKey key : expired) {
			removeSubscription(server, key, false, false);
		}
		saveToDisk();
		ChestSyncMod.LOGGER.info("Removed {} container subscription(s) that were not opened for 15 days",
				expired.size());
	}

	private static void process(MinecraftServer server, RootKey key) {
		Subscription subscription = SUBSCRIPTIONS.get(key);
		if (subscription == null) {
			return;
		}
		if (subscription.players.isEmpty()) {
			removeSubscription(server, key, false);
			return;
		}

		List<ServerPlayer> online = new ArrayList<>();
		for (UUID uuid : subscription.players) {
			ServerPlayer player = server.getPlayerList().getPlayer(uuid);
			if (player != null) {
				online.add(player);
			}
		}
		// Keep the persisted subscription untouched while none of its players are online.
		if (online.isEmpty()) {
			return;
		}

		ServerLevel level = server.getLevel(key.dimension());
		if (level == null) {
			removeSubscription(server, key, true);
			return;
		}

		Snapshot snapshot = takeSnapshot(level, subscription.positions, subscription.containerBlock);
		if (snapshot.status() == SnapshotStatus.UNLOADED) {
			return;
		}
		if (snapshot.status() == SnapshotStatus.INVALID) {
			removeSubscription(server, key, true);
			return;
		}

		if (subscription.lastSent == null || !sameContents(subscription.lastSent, snapshot.items())) {
			subscription.lastSent = snapshot.items();
			for (ServerPlayer player : online) {
				send(subscription, player, snapshot.items(), false);
			}
			subscription.pendingResync.clear();
			ChestSyncMod.LOGGER.debug("Pushed container update at {} in {} to {} player(s)",
					subscription.root.toShortString(), subscription.dimension.identifier(), online.size());
		} else {
			List<ServerPlayer> resync = new ArrayList<>();
			for (ServerPlayer player : online) {
				if (subscription.pendingResync.remove(player.getUUID())) {
					resync.add(player);
				}
			}
			for (ServerPlayer player : resync) {
				send(subscription, player, subscription.lastSent, false);
			}
			if (!resync.isEmpty()) {
				ChestSyncMod.LOGGER.debug("Resynced container at {} in {} for {} player(s)",
						subscription.root.toShortString(), subscription.dimension.identifier(), resync.size());
			}
		}
	}

	private static Snapshot takeSnapshot(ServerLevel level, List<BlockPos> positions, Identifier expectedBlock) {
		List<ItemStack> items = new ArrayList<>();

		for (BlockPos pos : positions) {
			if (!level.isLoaded(pos)) {
				return UNLOADED;
			}

			Identifier actualBlock = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock());
			if (!expectedBlock.equals(actualBlock)) {
				return INVALID;
			}

			BlockEntity blockEntity = level.getBlockEntity(pos);
			if (!(blockEntity instanceof Container container)) {
				return INVALID;
			}

			int size = container.getContainerSize();
			for (int i = 0; i < size; i++) {
				items.add(container.getItem(i).copy());
			}
		}

		return new Snapshot(SnapshotStatus.OK, List.copyOf(items));
	}

	private static boolean sameContents(List<ItemStack> first, List<ItemStack> second) {
		if (first.size() != second.size()) {
			return false;
		}
		for (int i = 0; i < first.size(); i++) {
			if (!ItemStack.matches(first.get(i), second.get(i))) {
				return false;
			}
		}
		return true;
	}

	private static void send(Subscription subscription, ServerPlayer player, List<ItemStack> items, boolean removed) {
		if (!ServerPlayNetworking.canSend(player, ContainerSyncPayload.TYPE)) {
			return;
		}
		ServerPlayNetworking.send(player, new ContainerSyncPayload(
				subscription.dimension.identifier(),
				subscription.root,
				subscription.positions,
				subscription.containerBlock,
				items,
				removed
		));
	}

	private static void broadcast(MinecraftServer server, Subscription subscription, List<ItemStack> items, boolean removed) {
		for (UUID uuid : List.copyOf(subscription.players)) {
			ServerPlayer player = server.getPlayerList().getPlayer(uuid);
			if (player != null) {
				send(subscription, player, items, removed);
			}
		}
	}

	private static void removeSubscription(MinecraftServer server, RootKey key, boolean notifyPlayers) {
		removeSubscription(server, key, notifyPlayers, true);
	}

	private static void removeSubscription(MinecraftServer server, RootKey key, boolean notifyPlayers, boolean save) {
		Subscription subscription = SUBSCRIPTIONS.remove(key);
		if (subscription == null) {
			return;
		}

		for (BlockPos pos : subscription.positions) {
			PART_INDEX.remove(new PartKey(key.dimension(), pos), key);
		}
		DIRTY.remove(key);

		if (notifyPlayers && server != null) {
			broadcast(server, subscription, List.of(), true);
		}

		if (save) {
			saveToDisk();
		}
	}

	public static void onServerStopping(MinecraftServer server) {
		if (loaded && loadedServer == server) {
			saveToDisk();
		}
	}

	public static void clear() {
		resetState();
		dataFile = null;
		loaded = false;
		loadedServer = null;
	}

	/////////////
	// PERSIST //
	/////////////

	private static void ensureLoaded(MinecraftServer server) {
		if (loaded && loadedServer == server) {
			return;
		}

		resetState();
		loaded = false;
		loadedServer = null;
		dataFile = null;

		try {
			Path file = server.getWorldPath(LevelResource.ROOT)
					.resolve(DATA_DIRECTORY)
					.resolve(DATA_FILE);
			dataFile = file;
			loadedServer = server;
			loaded = true;
			loadFromDisk();
		} catch (RuntimeException exception) {
			loaded = false;
			loadedServer = null;
			dataFile = null;
			ChestSyncMod.LOGGER.warn("Chest Sync could not resolve the world directory yet", exception);
		}
	}

	private static void resetState() {
		SUBSCRIPTIONS.clear();
		PART_INDEX.clear();
		DIRTY.clear();
		tickCounter = 0;
		// Trigger an expiry pass on the first tick after loading a world.
		cleanupCounter = CLEANUP_INTERVAL_TICKS;
	}

	private static void loadFromDisk() {
		if (dataFile == null || !Files.exists(dataFile)) {
			return;
		}

		try {
			String json = Files.readString(dataFile, StandardCharsets.UTF_8);
			SavedState state = GSON.fromJson(json, SavedState.class);
			if (state == null || state.subscriptions == null) {
				return;
			}

			long loadTime = System.currentTimeMillis();
			for (SavedSubscription saved : state.subscriptions) {
				if (saved == null
						|| saved.dimension == null
						|| saved.container == null
						|| saved.root == null
						|| saved.root.length != 3
						|| saved.positions == null
						|| saved.players == null) {
					continue;
				}

				Identifier dimensionId;
				Identifier containerId;
				try {
					dimensionId = Identifier.parse(saved.dimension);
					containerId = Identifier.parse(saved.container);
				} catch (RuntimeException exception) {
					continue;
				}

				ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION, dimensionId);
				BlockPos root = new BlockPos(saved.root[0], saved.root[1], saved.root[2]);

				Set<BlockPos> positionSet = new LinkedHashSet<>();
				for (int[] position : saved.positions) {
					if (position != null && position.length == 3) {
						positionSet.add(new BlockPos(position[0], position[1], position[2]));
					}
				}
				if (positionSet.isEmpty() || !positionSet.contains(root)) {
					continue;
				}

				Set<UUID> players = new HashSet<>();
				for (String value : saved.players) {
					try {
						players.add(UUID.fromString(value));
					} catch (IllegalArgumentException ignored) {
						// Ignore malformed UUID entries and keep the rest of the record.
					}
				}
				if (players.isEmpty()) {
					continue;
				}

				// Files created before 1.0.2 have no lastOpenedAt. Give those entries a fresh
				// 15-day window instead of deleting them immediately after an upgrade.
				long lastOpenedAt = saved.lastOpenedAt > 0 ? saved.lastOpenedAt : loadTime;

				RootKey key = new RootKey(dimension, root);
				Subscription subscription = SUBSCRIPTIONS.get(key);
				if (subscription == null) {
					subscription = new Subscription(dimension, root, containerId, new ArrayList<>(positionSet));
					subscription.lastOpenedAt = lastOpenedAt;
					SUBSCRIPTIONS.put(key, subscription);
					for (BlockPos pos : positionSet) {
						PART_INDEX.put(new PartKey(dimension, pos), key);
					}
				} else {
					subscription.lastOpenedAt = Math.max(subscription.lastOpenedAt, lastOpenedAt);
				}
				subscription.players.addAll(players);
			}

			if (!SUBSCRIPTIONS.isEmpty()) {
				ChestSyncMod.LOGGER.info("Loaded {} persisted container subscription(s) from {}",
						SUBSCRIPTIONS.size(), dataFile);
			}
		} catch (IOException | RuntimeException exception) {
			ChestSyncMod.LOGGER.warn("Failed to load persisted Chest Sync subscriptions from {}", dataFile, exception);
		}
	}

	private static void saveToDisk() {
		if (dataFile == null || !loaded) {
			return;
		}

		try {
			if (SUBSCRIPTIONS.isEmpty() && !Files.exists(dataFile)) {
				return;
			}

			SavedState state = new SavedState();
			state.subscriptions = new ArrayList<>();

			List<Map.Entry<RootKey, Subscription>> entries = new ArrayList<>(SUBSCRIPTIONS.entrySet());
			entries.sort(Comparator
					.comparing((Map.Entry<RootKey, Subscription> entry) -> entry.getKey().dimension().identifier().toString())
					.thenComparingLong(entry -> entry.getKey().root().asLong()));

			for (Map.Entry<RootKey, Subscription> entry : entries) {
				Subscription subscription = entry.getValue();
				SavedSubscription saved = new SavedSubscription();
				saved.dimension = subscription.dimension.identifier().toString();
				saved.root = toIntArray(subscription.root);
				saved.positions = subscription.positions.stream()
						.map(SubscriptionManager::toIntArray)
						.toList();
				saved.container = subscription.containerBlock.toString();
				saved.lastOpenedAt = subscription.lastOpenedAt;
				saved.players = subscription.players.stream()
						.map(UUID::toString)
						.sorted()
						.toList();
				state.subscriptions.add(saved);
			}

			Path parent = dataFile.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}

			Path temporary = dataFile.resolveSibling(dataFile.getFileName() + ".tmp");
			Files.writeString(temporary, GSON.toJson(state), StandardCharsets.UTF_8);
			try {
				Files.move(temporary, dataFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException ignored) {
				Files.move(temporary, dataFile, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException | RuntimeException exception) {
			ChestSyncMod.LOGGER.warn("Failed to save persistent Chest Sync subscriptions to {}", dataFile, exception);
		}
	}

	private static int[] toIntArray(BlockPos pos) {
		return new int[]{pos.getX(), pos.getY(), pos.getZ()};
	}

	private static final class SavedState {
		int version = 1;
		List<SavedSubscription> subscriptions;
	}

	private static final class SavedSubscription {
		String dimension;
		int[] root;
		List<int[]> positions;
		String container;
		long lastOpenedAt;
		List<String> players;
	}
}
