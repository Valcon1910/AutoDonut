package com.autodonut.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;

import com.autodonut.client.auction.AutoAuctionController;

/**
 * Scrolling the hotbar while a listing is on its way would tell the server about the new slot,
 * and Donut would sell whatever is there instead. The new slot is sent right after the listing.
 */
@Mixin(MultiPlayerGameMode.class)
public abstract class MultiPlayerGameModeMixin {
	@Inject(method = "ensureHasSentCarriedItem", at = @At("HEAD"), cancellable = true, require = 0)
	private void autodonut$keepListedSlot(CallbackInfo ci) {
		if (AutoAuctionController.get().guardingInput()) ci.cancel();
	}
}
