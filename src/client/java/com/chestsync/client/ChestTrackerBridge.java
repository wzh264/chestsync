package com.chestsync.client;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import com.chestsync.ChestSyncMod;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;

/**
 * Optional integration with ChestTracker. Reflection is used so this mod can be built
 * and loaded without a compile-time dependency on ChestTracker or its bundled libraries.
 */
final class ChestTrackerBridge {
	private static final boolean PRESENT = FabricLoader.getInstance().isModLoaded("chesttracker");
	private static final AtomicBoolean WARNED = new AtomicBoolean();

	private static final String MEMORY_BANK_ACCESS = "red.jackf.chesttracker.api.memory.MemoryBankAccess";
	private static final String MEMORY_BANK = "red.jackf.chesttracker.api.memory.MemoryBank";
	private static final String MEMORY = "red.jackf.chesttracker.api.memory.Memory";
	private static final String MEMORY_BUILDER = "red.jackf.chesttracker.api.providers.MemoryBuilder";

	private ChestTrackerBridge() {
	}

	static boolean isPresent() {
		return PRESENT;
	}

	static void update(
			Identifier dimension,
			BlockPos root,
			List<BlockPos> positions,
			Block containerBlock,
			List<ItemStack> items
	) {
		if (!PRESENT) {
			return;
		}

		try {
			Object bank = loadedBank();
			if (bank == null) {
				return;
			}

			Class<?> bankClass = Class.forName(MEMORY_BANK);
			Class<?> memoryClass = Class.forName(MEMORY);
			Class<?> builderClass = Class.forName(MEMORY_BUILDER);

			// Keep the custom name that ChestTracker itself recorded when the container was closed.
			Component customName = null;
			Object existing = bankClass.getMethod("getMemory", Identifier.class, BlockPos.class)
					.invoke(bank, dimension, root);
			if (existing instanceof Optional<?> optional && optional.isPresent()) {
				Object memory = optional.get();
				Object savedName = memoryClass.getMethod("savedName").invoke(memory);
				if (savedName instanceof Component component) {
					customName = component;
				}
			}

			Object builder = builderClass.getMethod("create", List.class).invoke(null, items);
			if (customName != null) {
				builder = builderClass.getMethod("withCustomName", Component.class).invoke(builder, customName);
			}
			if (containerBlock != null) {
				builder = builderClass.getMethod("inContainer", Block.class).invoke(builder, containerBlock);
			}

			List<BlockPos> otherPositions = new ArrayList<>();
			for (BlockPos pos : positions) {
				if (!pos.equals(root)) {
					otherPositions.add(pos);
				}
			}
			if (!otherPositions.isEmpty()) {
				builder = builderClass.getMethod("otherPositions", List.class).invoke(builder, otherPositions);
			}

			Object memory = builderClass.getMethod("build").invoke(builder);
			Method addMemory = bankClass.getMethod("addMemory", Identifier.class, BlockPos.class, memoryClass);
			addMemory.invoke(bank, dimension, root, memory);
		} catch (Throwable throwable) {
			warn(throwable);
		}
	}

	static void remove(Identifier dimension, BlockPos root, List<BlockPos> positions) {
		if (!PRESENT) {
			return;
		}

		try {
			Object bank = loadedBank();
			if (bank == null) {
				return;
			}

			Class<?> bankClass = Class.forName(MEMORY_BANK);
			Method removeMemory = bankClass.getMethod("removeMemory", Identifier.class, BlockPos.class);

			removeMemory.invoke(bank, dimension, root);
			for (BlockPos pos : positions) {
				if (!pos.equals(root)) {
					removeMemory.invoke(bank, dimension, pos);
				}
			}
		} catch (Throwable throwable) {
			warn(throwable);
		}
	}

	private static Object loadedBank() throws Exception {
		Class<?> accessClass = Class.forName(MEMORY_BANK_ACCESS);
		Object access = accessClass.getField("INSTANCE").get(null);
		Object loaded = accessClass.getMethod("getLoaded").invoke(access);
		if (loaded instanceof Optional<?> optional) {
			return optional.orElse(null);
		}
		return null;
	}

	private static void warn(Throwable throwable) {
		if (WARNED.compareAndSet(false, true)) {
			ChestSyncMod.LOGGER.warn("ChestTracker integration failed; container updates will not be applied to ChestTracker.", throwable);
		}
	}
}
