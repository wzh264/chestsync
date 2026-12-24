package com.chestsync.mixin;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.chestsync.server.SubscriptionManager;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

@Mixin(BlockEntity.class)
public abstract class BlockEntityMixin {
	@Shadow
	@Nullable
	protected Level level;

	@Shadow
	@Final
	protected BlockPos worldPosition;

	@Inject(method = "setChanged", at = @At("HEAD"))
	private void chestsync$afterSetChanged(CallbackInfo ci) {
		if (this.level instanceof ServerLevel serverLevel) {
			SubscriptionManager.markDirty(serverLevel, this.worldPosition);
		}
	}
}
