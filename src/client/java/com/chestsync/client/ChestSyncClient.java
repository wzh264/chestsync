package com.chestsync.client;

import com.chestsync.network.ContainerSyncPayload;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;

public final class ChestSyncClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientPlayNetworking.registerGlobalReceiver(ContainerSyncPayload.TYPE, (payload, context) -> {
			context.client().execute(() -> {
				if (!ChestTrackerBridge.isPresent()) {
					return;
				}

				if (payload.removed()) {
					ChestTrackerBridge.remove(payload.dimension(), payload.root(), payload.positions());
				} else {
					Block block = BuiltInRegistries.BLOCK.getValue(payload.containerBlock());
					ChestTrackerBridge.update(
							payload.dimension(),
							payload.root(),
							payload.positions(),
							block,
							payload.items()
					);
				}
			});
		});
	}
}
