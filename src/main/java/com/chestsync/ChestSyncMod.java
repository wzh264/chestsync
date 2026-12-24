package com.chestsync;

import com.chestsync.network.ContainerSyncPayload;
import com.chestsync.server.SubscriptionManager;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.Join;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ChestSyncMod implements ModInitializer {
	public static final String MOD_ID = "chestsync";
	public static final Logger LOGGER = LoggerFactory.getLogger("chestsync");

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	@Override
	public void onInitialize() {
		PayloadTypeRegistry.clientboundPlay().register(ContainerSyncPayload.TYPE, ContainerSyncPayload.STREAM_CODEC);

		ServerTickEvents.END_SERVER_TICK.register(server -> SubscriptionManager.tick(server));
		ServerPlayConnectionEvents.JOIN.register((Join) (handler, sender, server) -> {
			ServerPlayer player = handler.player;
			if (player != null) {
				server.execute(() -> SubscriptionManager.onPlayerJoin(server, player));
			}
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> SubscriptionManager.onServerStopping(server));
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> SubscriptionManager.clear());

		LOGGER.info("Chest Sync loaded for Minecraft 26.3");
	}
}
