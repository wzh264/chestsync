package com.chestsync.server;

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

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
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

/**
 * Tracks which players have opened which container and pushes content changes only to those players.
 */
public final class SubscriptionManager {
	private static final int VALIDATION_INTERVAL_TICKS = 20;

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

	private SubscriptionManager() {
	}

	/**
	 * Called server-side after a player successfully opened a container menu.
	 */
	public static void onMenuOpened(ServerPlayer player, AbstractContainerMenu menu) {
		if (!ServerPlayNetworking.canSend(player, ContainerSyncPayload.TYPE)) {
			return;
		}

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

		ServerLevel level = player.level();
		Identifier blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(root).getBlock());
		if (blockId == null) {
			return;
		}

		Snapshot snapshot = takeSnapshot(level, positions, blockId);
		if (snapshot.status() != SnapshotStatus.OK) {
			return;
		}

		MinecraftServer server = level.getServer();
		RootKey key = new RootKey(level.dimension(), root);

		// A different subscription already owns one of these positions (for example, a double chest
		// that used to be a single chest). Drop it; those players have to reopen the new container.
		for (BlockPos pos : positions) {
			RootKey other = PART_INDEX.get(new PartKey(level.dimension(), pos));
			if (other != null && !other.equals(key)) {
				removeSubscription(server, other, true);
			}
		}

		Subscription existing = SUBSCRIPTIONS.get(key);
		if (existing != null
				&& (!existing.positions.equals(positions) || !existing.containerBlock.equals(blockId))) {
			removeSubscription(server, key, true);
			existing = null;
		}

		if (existing == null) {
			existing = new Subscription(level.dimension(), root, blockId, positions);
			existing.lastSent = snapshot.items();
			SUBSCRIPTIONS.put(key, existing);
			for (BlockPos pos : positions) {
				PART_INDEX.put(new PartKey(level.dimension(), pos), key);
			}
		}

		existing.players.add(player.getUUID());
		if (existing.lastSent != null) {
			send(existing, player, existing.lastSent, false);
		}
		DIRTY.add(key);
		ChestSyncMod.LOGGER.debug("Subscribed {} to container {} at {} in {} ({} positions)",
				player.getScoreboardName(), blockId, root.toShortString(),
				level.dimension().identifier(), positions.size());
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

	public static void tick(MinecraftServer server) {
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
		// and for containers that were broken while we were not looking.
		if (tickCounter % VALIDATION_INTERVAL_TICKS == 0) {
			for (RootKey key : new ArrayList<>(SUBSCRIPTIONS.keySet())) {
				process(server, key);
			}
		}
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

		if (subscription.lastSent != null && sameContents(subscription.lastSent, snapshot.items())) {
			return;
		}

		subscription.lastSent = snapshot.items();
		broadcast(server, subscription, snapshot.items(), false);
		ChestSyncMod.LOGGER.debug("Pushed container update at {} in {} to {} player(s)",
				subscription.root.toShortString(), subscription.dimension.identifier(), subscription.players.size());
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
	}

	public static void onDisconnect(UUID playerId) {
		List<RootKey> empty = new ArrayList<>();
		for (Map.Entry<RootKey, Subscription> entry : SUBSCRIPTIONS.entrySet()) {
			Subscription subscription = entry.getValue();
			if (subscription.players.remove(playerId) && subscription.players.isEmpty()) {
				empty.add(entry.getKey());
			}
		}
		for (RootKey key : empty) {
			removeSubscription(null, key, false);
		}
	}

	public static void clear() {
		SUBSCRIPTIONS.clear();
		PART_INDEX.clear();
		DIRTY.clear();
		tickCounter = 0;
	}
}
