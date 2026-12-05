package com.autodonut.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;

import com.autodonut.client.auction.AutoAuctionController;

/**
 * While a listing is on its way to the server, the game's key actions (attack, use, drop, hotbar
 * number keys, inventory, ...) wait a moment. Their presses stay queued and run as soon as the
 * listing is done, so nothing is lost; movement and the camera aren't handled here and carry on.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
	@Inject(method = "handleKeybinds", at = @At("HEAD"), cancellable = true, require = 0)
	private void autodonut$holdActionsWhileListing(CallbackInfo ci) {
		if (AutoAuctionController.get().guardingInput()) ci.cancel();
	}
}
