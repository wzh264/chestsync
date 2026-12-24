package com.chestsync.network;

import java.util.ArrayList;
import java.util.List;

import com.chestsync.ChestSyncMod;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/**
 * Server-to-client container contents snapshot.
 *
 * <p>The server only sends this to players that have actually opened the container
 * at least once in the current session.</p>
 */
public record ContainerSyncPayload(
		Identifier dimension,
		BlockPos root,
		List<BlockPos> positions,
		Identifier containerBlock,
		List<ItemStack> items,
		boolean removed
) implements CustomPacketPayload {
	public static final Type<ContainerSyncPayload> TYPE = new Type<>(
			Identifier.fromNamespaceAndPath(ChestSyncMod.MOD_ID, "container_sync")
	);

	public static final StreamCodec<RegistryFriendlyByteBuf, ContainerSyncPayload> STREAM_CODEC = new StreamCodec<>() {
		@Override
		public ContainerSyncPayload decode(RegistryFriendlyByteBuf buf) {
			Identifier dimension = Identifier.STREAM_CODEC.decode(buf);
			BlockPos root = BlockPos.STREAM_CODEC.decode(buf);

			int positionCount = buf.readVarInt();
			List<BlockPos> positions = new ArrayList<>(positionCount);
			for (int i = 0; i < positionCount; i++) {
				positions.add(BlockPos.STREAM_CODEC.decode(buf));
			}

			Identifier containerBlock = Identifier.STREAM_CODEC.decode(buf);
			List<ItemStack> items = ItemStack.OPTIONAL_LIST_STREAM_CODEC.decode(buf);
			boolean removed = buf.readBoolean();
			return new ContainerSyncPayload(
					dimension,
					root,
					List.copyOf(positions),
					containerBlock,
					List.copyOf(items),
					removed
			);
		}

		@Override
		public void encode(RegistryFriendlyByteBuf buf, ContainerSyncPayload payload) {
			Identifier.STREAM_CODEC.encode(buf, payload.dimension());
			BlockPos.STREAM_CODEC.encode(buf, payload.root());

			buf.writeVarInt(payload.positions().size());
			for (BlockPos pos : payload.positions()) {
				BlockPos.STREAM_CODEC.encode(buf, pos);
			}

			Identifier.STREAM_CODEC.encode(buf, payload.containerBlock());
			ItemStack.OPTIONAL_LIST_STREAM_CODEC.encode(buf, payload.items());
			buf.writeBoolean(payload.removed());
		}
	};

	@Override
	public Type<ContainerSyncPayload> type() {
		return TYPE;
	}
}
