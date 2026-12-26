package com.autodonut.client.auction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import com.autodonut.AutoDonut;
import com.autodonut.client.auction.MarketPrices.Quote;

/**
 * Looks up what an item sells for on /ah, for Auto Auction items priced from the market. It runs
 * "/ah &lt;item&gt;" off screen while the player stands still, reads up to three pages, leaves out the
 * player's own listings and remembers the result for a few minutes. It never clicks a listing.
 */
public final class MarketWatch {
	private static final MarketWatch INSTANCE = new MarketWatch();
	/** A price counts for this long, and is looked up again a little before that. */
	private static final long FRESH_MS = 6 * 60_000;
	private static final long REFRESH_MS = 4 * 60_000;
	private static final long STEP_TIMEOUT_MS = 6_000;
	private static final long STILL_MS = 1_000;
	private static final int MAX_PAGES = 3;

	private enum Phase { IDLE, OPENING, SCANNING, PAGING }

	private final Humanizer humanizer = new Humanizer(new Random());
	private final Map<String, Quote> quotes = new HashMap<>();
	/** Items waiting to be looked up, oldest request first. */
	private final Map<String, ItemStack> queue = new LinkedHashMap<>();
	private final Map<String, Long> retryAt = new HashMap<>();
	private Phase phase = Phase.IDLE;
	private long phaseUntil;
	private long nextAt;
	private long lastMovedAt;
	private String key = "";
	private ItemStack item = ItemStack.EMPTY;
	private Screen phantom;
	private int pages;
	private String pageSignature = "";
	private final List<Double> found = new ArrayList<>();

	private MarketWatch() {
	}

	public static MarketWatch get() {
		return INSTANCE;
	}

	public boolean busy() {
		return phase != Phase.IDLE;
	}

	/** What is being looked up or waiting to be, for the status line; empty when nothing is. */
	public String status() {
		if (busy()) return "Checking the price of " + name(item);
		if (queue.isEmpty()) return "";
		String next = name(queue.values().iterator().next());
		return System.currentTimeMillis() - lastMovedAt < STILL_MS ? "Stand still to check the price of " + next
				: "Next price check: " + next;
	}

	/** The last known price if it is still recent, without asking for a new one. */
	public Quote peek(ItemStack stack) {
		Quote q = quotes.get(variant(stack));
		return q != null && System.currentTimeMillis() - q.at() < FRESH_MS ? q : null;
	}

	/** A recent price for this item, or null: then it has been queued to be looked up. */
	public Quote quote(ItemStack stack) {
		String k = variant(stack);
		long now = System.currentTimeMillis();
		Quote q = quotes.get(k);
		boolean fresh = q != null && now - q.at() < FRESH_MS;
		if (fresh && now - q.at() < REFRESH_MS) return q;
		if (now >= retryAt.getOrDefault(k, 0L)) queue.putIfAbsent(k, stack.copyWithCount(1));
		return fresh ? q : null;
	}

	/**
	 * Items are only compared with the same kind: same enchantments, potion and contents, and
	 * damaged ones only with damaged ones.
	 */
	static String variant(ItemStack s) {
		return ItemIndex.idOf(s.getItem()) + "|" + s.get(DataComponents.ENCHANTMENTS) + "|" + s.get(DataComponents.STORED_ENCHANTMENTS)
				+ "|" + s.get(DataComponents.POTION_CONTENTS) + "|" + contents(s) + "|" + s.isDamaged();
	}

	private static String contents(ItemStack s) {
		var c = s.get(DataComponents.CONTAINER);
		return c == null ? "" : Integer.toString(c.hashCode());
	}

	private static String name(ItemStack s) {
		return s.isEmpty() ? "" : s.getItem().getName(s).getString();
	}

	public void onDisconnect() {
		stop(false);
		queue.clear();
		quotes.clear();
		retryAt.clear();
	}

	/** Ends a lookup, closing its menu. An unfinished one goes back in the queue. */
	public void stop(boolean again) {
		LocalPlayer player = Minecraft.getInstance().player;
		Screen p = phantom;
		phantom = null;
		boolean wasBusy = busy();
		phase = Phase.IDLE;
		if (player != null && p instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu
				&& player.containerMenu != player.inventoryMenu) {
			player.closeContainer();
		}
		if (wasBusy) {
			nextAt = System.currentTimeMillis() + humanizer.between(1_500, 3_500);
			if (again) queue.putIfAbsent(key, item);
		}
	}

	/** Keeps the lookup's menus off screen (see GuiMixin). */
	public boolean onSetScreen(Screen screen) {
		if (screen == null || !busy()) return false;
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null && screen instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu
				&& player.containerMenu != player.inventoryMenu) {
			phantom = screen;
			return true;
		}
		// The player opened something of their own: give way.
		stop(true);
		return false;
	}

	public boolean isHidden(Screen screen) {
		return screen != null && busy() && screen == phantom;
	}

	public void tick(Minecraft mc) {
		LocalPlayer player = mc.player;
		if (player == null || mc.gameMode == null) return;
		long now = System.currentTimeMillis();
		var v = player.getDeltaMovement();
		var o = mc.options;
		if (v.x * v.x + v.z * v.z > 0.003 || o.keyUp.isDown() || o.keyDown.isDown() || o.keyLeft.isDown()
				|| o.keyRight.isDown() || o.keyJump.isDown()) lastMovedAt = now;
		boolean still = now - lastMovedAt >= STILL_MS;
		AutoAuctionController auction = AutoAuctionController.get();
		boolean flow = com.autodonut.client.flow.FlowRunner.get().pricing();
		boolean allowed = (auction.isActive() || flow) && !auction.inCombat() && !auction.lagging();
		if (phase == Phase.IDLE) {
			if (!auction.isActive() && !flow) queue.clear();
			if (!flow && com.autodonut.client.flow.FlowRunner.get().busy()) return;
			if (queue.isEmpty() || !allowed || !still || now < nextAt) return;
			if (mc.gui.screen() != null || player.containerMenu != player.inventoryMenu || auction.busy()
					|| AuctionSlots.get().pending() || AuctionSlots.get().closingLateMenus() || AutoBuyController.get().busy()) return;
			key = queue.keySet().iterator().next();
			item = queue.remove(key);
			found.clear();
			pages = 0;
			player.connection.sendCommand("ah " + name(item));
			phase = Phase.OPENING;
			phaseUntil = now + STEP_TIMEOUT_MS;
			return;
		}
		if (!allowed || !still) {
			// Donut closes menus when you move; look it up again once standing still.
			stop(true);
			return;
		}
		if (phantom instanceof AbstractContainerScreen<?> c && c.getMenu() != player.containerMenu) phantom = null;
		boolean open = phantom != null;
		AbstractContainerMenu menu = player.containerMenu;
		switch (phase) {
			case OPENING -> {
				if (open) {
					phase = Phase.SCANNING;
					phaseUntil = now + humanizer.between(450, 900);
				} else if (now > phaseUntil) {
					AutoDonut.LOGGER.warn("[AutoDonut] /ah didn't open for a price check of {}", name(item));
					retryAt.put(key, now + 30_000);
					stop(false);
				}
			}
			case SCANNING -> {
				if (now < phaseUntil) return;
				if (!open) {
					retryAt.put(key, now + 30_000);
					stop(false);
					return;
				}
				readPage(menu, player.getGameProfile().name());
				pages++;
				int next = pages < MAX_PAGES ? AuctionSlots.findSlot(menu, "next") : -1;
				pageSignature = AuctionSlots.signature(menu);
				if (next < 0 || !InventoryActions.leftClick(mc, menu.containerId, next)) {
					finish(now);
					return;
				}
				phase = Phase.PAGING;
				phaseUntil = now + 2_500;
			}
			case PAGING -> {
				if (open && !AuctionSlots.signature(menu).equals(pageSignature)) {
					phase = Phase.SCANNING;
					phaseUntil = now + humanizer.between(350, 700);
				} else if (now > phaseUntil) {
					// No further page.
					finish(now);
				}
			}
			default -> { }
		}
	}

	private void readPage(AbstractContainerMenu menu, String self) {
		int container = Math.max(0, menu.slots.size() - 36);
		for (int i = 0; i < container; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (s.isEmpty() || s.getItem() != item.getItem() || !variant(s).equals(key) || mentions(s, self)) continue;
			long price = AutoBuyController.priceOf(s);
			if (price > 0) found.add(price / (double) s.getCount());
		}
	}

	/** Whether a listing's text names the player: one of their own. */
	private static boolean mentions(ItemStack s, String self) {
		ItemLore lore = s.get(DataComponents.LORE);
		if (lore == null) return false;
		Pattern p = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(self.toLowerCase(Locale.ROOT)) + "(?![A-Za-z0-9_])");
		return lore.lines().stream().anyMatch(l -> p.matcher(l.getString().toLowerCase(Locale.ROOT)).find());
	}

	private void finish(long now) {
		Quote q = MarketPrices.quote(found, now);
		quotes.put(key, q);
		AutoDonut.LOGGER.info("[AutoDonut] Price of {}: lowest {}, middle {}, {} listings", name(item), q.lowest(), q.middle(), q.listings());
		stop(false);
	}
}
