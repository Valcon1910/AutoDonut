package com.autodonut.client.flow;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** A chest or crafting table the player picked: where it is and what it was called. */
public record Spot(String dimension, BlockPos pos, String name) {
	public static Spot parse(String s) {
		String[] a = s.split("\\|", 5);
		if (a.length != 5) return null;
		try {
			return new Spot(a[0], new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3])), a[4]);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	public static Spot of(Level level, BlockPos pos) {
		return new Spot(level.dimension().identifier().toString(), pos.immutable(),
				level.getBlockState(pos).getBlock().getName().getString());
	}

	public String save() {
		return dimension + "|" + pos.getX() + "|" + pos.getY() + "|" + pos.getZ() + "|" + name;
	}

	public String label() {
		return name + " " + pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}

	public boolean in(Level level) {
		return level.dimension().identifier().toString().equals(dimension);
	}
}
