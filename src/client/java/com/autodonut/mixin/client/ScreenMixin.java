package com.autodonut.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.gui.screens.Screen;

import com.autodonut.client.auction.AutoAuctionController;
import com.autodonut.client.auction.AutoBuyController;

/** Skips drawing auction menus while Auto Auction / Auto Buy click them in the background. */
@Mixin(Screen.class)
public abstract class ScreenMixin {
	@Inject(method = "extractRenderStateWithTooltipAndSubtitles", at = @At("HEAD"), cancellable = true, require = 0)
	private void autodonut$hideConfirmMenu(CallbackInfo ci) {
		Screen self = (Screen) (Object) this;
		if (com.autodonut.client.auction.MarketWatch.get().isHidden(self) || com.autodonut.client.auction.AuctionSlots.get().isHidden(self) || AutoAuctionController.get().isHidden(self) || AutoBuyController.get().isHidden(self)) ci.cancel();
	}

	/** The status badge goes on top of the menu, where its blur can't wash it out. */
	@Inject(method = "extractRenderStateWithTooltipAndSubtitles", at = @At("TAIL"), require = 0)
	private void autodonut$statusOverMenu(net.minecraft.client.gui.GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta, CallbackInfo ci) {
		com.autodonut.client.ui.StatusHud.extractOverScreen(graphics, (Screen) (Object) this);
	}
}
