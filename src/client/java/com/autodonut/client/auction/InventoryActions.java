package com.autodonut.client.auction;

import java.lang.reflect.Method;


import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import com.autodonut.AutoDonut;

/** Inventory helpers that go through the normal client -> server click packets. */
public final class InventoryActions {
	private static Method clickMethod;
	private static boolean lookedUp;

	private InventoryActions() {
	}

	/**
	 * Swaps the item in a player-inventory menu slot with a hotbar slot (like pressing a number
	 * key over it). Used to put an item in the held slot for an instant and back again.
	 */
	public static boolean swap(Minecraft mc, int menuSlot, int hotbarSlot) {
		LocalPlayer player = mc.player;
		if (player == null || player.containerMenu != player.inventoryMenu) return false;
		return click(mc, player.inventoryMenu.containerId, menuSlot, hotbarSlot, "SWAP");
	}

	/**
	 * Asks the server to resend the whole inventory. Sends a click outside the window with an
	 * empty cursor (does nothing) under a state id the server won't match, which makes a vanilla
	 * server answer with its full inventory instead of only the changes.
	 */
	public static void requestFullSync(LocalPlayer player) {
		AbstractContainerMenu menu = player.inventoryMenu;
		player.connection.send(new ServerboundContainerClickPacket(menu.containerId, menu.getStateId() ^ 0x5A5A5A,
				(short) AbstractContainerMenu.SLOT_CLICKED_OUTSIDE, (byte) 0, ContainerInput.PICKUP,
				new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
	}

	/** Whether inventory clicks can be sent (the click method was found). */
	public static boolean available(Minecraft mc) {
		return mc.gameMode == null ? !lookedUp || clickMethod != null : lookup(mc);
	}

	/** Left-clicks a slot of the open container, like a normal mouse click. */
	public static boolean leftClick(Minecraft mc, int containerId, int menuSlot) {
		return click(mc, containerId, menuSlot, 0, "PICKUP");
	}

	/**
	 * Sends a container click through MultiPlayerGameMode. The method is found by its shape
	 * (int, int, int, click-type enum, Player) so this keeps working if Mojang renames it.
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static boolean click(Minecraft mc, int containerId, int slot, int button, String type) {
		return clickRaw(mc, containerId, slot, button, type);
	}

	/** Shift-click: moves the stack to the other side of the open container. */
	public static boolean quickMove(Minecraft mc, int containerId, int slot) {
		return clickRaw(mc, containerId, slot, 0, "QUICK_MOVE");
	}

	/** Normal click (button 0 = left, 1 = right) on a slot of the given container. */
	public static boolean click(Minecraft mc, int containerId, int slot, int button) {
		return clickRaw(mc, containerId, slot, button, "PICKUP");
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static boolean clickRaw(Minecraft mc, int containerId, int slot, int button, String type) {
		LocalPlayer player = mc.player;
		if (player == null || mc.gameMode == null || !lookup(mc)) return false;
		try {
			Object clickType = Enum.valueOf((Class) clickMethod.getParameterTypes()[3], type);
			clickMethod.invoke(mc.gameMode, containerId, slot, button, clickType, player);
			return true;
		} catch (ReflectiveOperationException | RuntimeException e) {
			AutoDonut.LOGGER.error("Container click failed", e);
			return false;
		}
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static boolean lookup(Minecraft mc) {
		if (lookedUp) return clickMethod != null;
		lookedUp = true;
		for (Method m : mc.gameMode.getClass().getMethods()) {
			Class<?>[] t = m.getParameterTypes();
			if (t.length == 5 && t[0] == int.class && t[1] == int.class && t[2] == int.class
					&& t[3].isEnum() && t[4].isAssignableFrom(LocalPlayer.class)) {
				try {
					Enum.valueOf((Class) t[3], "PICKUP");
					clickMethod = m;
					return true;
				} catch (IllegalArgumentException ignored) {
					// Not the click method.
				}
			}
		}
		AutoDonut.LOGGER.warn("Could not find the container click method");
		return false;
	}
}
