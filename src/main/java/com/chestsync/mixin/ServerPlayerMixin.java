package com.chestsync.mixin;

import java.util.OptionalInt;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.chestsync.server.SubscriptionManager;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
	@Inject(method = "openMenu(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;", at = @At("RETURN"))
	private void chestsync$afterOpenMenu(MenuProvider provider, CallbackInfoReturnable<OptionalInt> cir) {
		if (cir.getReturnValue().isEmpty()) {
			return;
		}

		ServerPlayer player = (ServerPlayer) (Object) this;
		SubscriptionManager.onMenuOpened(player, player.containerMenu);
	}
}
