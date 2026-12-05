package com.autodonut.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;

import com.autodonut.client.auction.AutoAuctionController;

/**
 * Micro-pause: for the half second Auto Auction moves an item and answers the sell menu, the
 * player's movement keys are ignored (they stay held, so walking resumes by itself). Donut
 * teleports players back who move while a menu is open or items are being moved. Sneaking is kept
 * so nobody falls off an edge.
 */
@Mixin(KeyboardInput.class)
public abstract class KeyboardInputMixin extends ClientInput {
	@Inject(method = "tick", at = @At("TAIL"), require = 0)
	private void autodonut$microPause(CallbackInfo ci) {
		if (!AutoAuctionController.get().freezingMovement()) return;
		boolean shift = this.keyPresses.shift();
		this.keyPresses = new Input(false, false, false, false, false, shift, false);
		this.moveVector = Vec2.ZERO;
	}
}
