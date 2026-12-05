package com.autodonut.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;

/** The hotbar slot the game last told the server about, so AutoDonut's own slot changes stay in step. */
@Mixin(MultiPlayerGameMode.class)
public interface MultiPlayerGameModeAccessor {
	@Accessor("carriedIndex")
	void autodonut$setCarriedIndex(int index);
}
