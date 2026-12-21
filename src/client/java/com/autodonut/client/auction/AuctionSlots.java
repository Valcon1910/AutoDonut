package com.autodonut.client.auction;

import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

import com.autodonut.AutoDonut;
import com.autodonut.client.ServerContext;
import com.autodonut.client.config.AutoDonutConfig;

/**
 * Keeps track of how many of your auction slots are in use, so Auto Auction knows when they're
 * full without having to try a listing.
 *
 * <p>Right after joining, it opens /ah → "Your Items" off screen and counts the listing area: a
 * gray glass pane is a free slot, a red one is locked (no Donut+ / ++), anything else is one of
 * your listings. With more pages (Donut+ / ++) it follows the "Next page" arrow. After that the
 * count is kept up to date from chat: a listing adds one, "<player> bought your ..." frees one, and
 * "You have too many listed items" means full. When full, Auto Auction waits for a sale message.
 */
public final class AuctionSlots {
	private static final AuctionSlots INSTANCE = new AuctionSlots();

	public static AuctionSlots get() {
		return INSTANCE;
	}

	private enum Phase { IDLE, OPEN_AH, OPEN_YOURS, READ, NEXT_PAGE }

	/** Wait after joining before the check, so the world and the server's plugins are ready. */
	private static final long JOIN_DELAY_MS = 3_000;
	private static final long STEP_TIMEOUT_MS = 6_000;
	private static final int MAX_PAGES = 6;

	private Phase phase = Phase.IDLE;
	private long phaseUntil;
	private long checkAt;
	private Screen phantom;
	private int containerId = -1;
	private int pages;
	private int pageUsed;
	private int pageFree;
	private String pageSignature = "";
	private final java.util.Set<String> seenPages = new java.util.HashSet<>();

	/** Listings in use, and the plan's total; -1 until known. */
	private int used = -1;
	private int max = -1;
	/** Set by "too many listed items" when the count wasn't known (or was off). */
	private boolean fullReported;
	/** Counts of the check in progress; they replace used/max only once the check completes. */
	private int countUsed;
	private int countMax;
	private int tries;
	/** After a check gave up, an /ah menu that still arrives is closed instead of shown, until then. */
	private long lateMenuUntil;
	/** Titles of the menus the check went through, to recognise them when Donut reopens one. */
	private final java.util.Set<String> seenTitles = new java.util.HashSet<>();

	private AuctionSlots() {
	}

	public boolean busy() {
		return phase != Phase.IDLE;
	}

	/** True from joining until the slot check has finished (or given up): Auto Auction waits. */
	public boolean pending() {
		return busy() || (checkAt != 0 && ServerContext.isOnDonut() && AutoDonutConfig.get().autoAuctionEnabled);
	}

	public boolean known() {
		return max >= 0 && used >= 0;
	}

	/** Whether every auction slot is in use, so listing would be refused. */
	public boolean full() {
		return fullReported || (known() && used >= max);
	}

	public int used() {
		return used;
	}

	public int max() {
		return max;
	}

	public void onJoin() {
		reset();
		// The last known count stays until the new check replaces it, so a check that fails can't
		// make full slots look free.
		tries = 0;
		checkAt = System.currentTimeMillis() + JOIN_DELAY_MS;
	}

	public void onDisconnect() {
		reset();
		checkAt = 0;
	}

	/** A listing went through. */
	public void onListed() {
		if (used >= 0) used++;
	}

	/** Chat from the server: a sale frees a slot, "too many listed items" means full. */
	public void onGameMessage(String lower) {
		if (lower.contains(" bought your ") || lower.contains("you collected your item")) {
			if (used > 0) used--;
			if (fullReported && known() && used >= max) used = max - 1;
			fullReported = false;
		} else if (lower.contains("too many listed items")) {
			fullReported = true;
			if (max >= 0) used = max;
		}
	}

	private void reset() {
		if (phase != Phase.IDLE) {
			closeAuctionMenu();
			// Donut can reopen the main /ah menu when Your Items closes: keep closing auction
			// menus for a few seconds after the check.
			lateMenuUntil = Math.max(lateMenuUntil, System.currentTimeMillis() + 6_000);
		}
		phase = Phase.IDLE;
		phantom = null;
		containerId = -1;
	}

	/** Whether a screen is one of Donut's auction menus (/ah, Your Items...). */
	private boolean isAuctionMenu(Screen screen) {
		if (!(screen instanceof AbstractContainerScreen<?> c)) return false;
		String t = screen.getTitle().getString().toLowerCase(Locale.ROOT);
		// By title, by a title seen during the check (Donut's /ah home has its own title), or by
		// content: the /ah home is the menu with the "Your Items" chest in it.
		return t.contains("auction") || t.contains("your items") || seenTitles.contains(t)
				|| findSlot(c.getMenu(), "your items") >= 0;
	}

	/**
	 * Closes the check's menu exactly like pressing Escape: the screen's own close, which also
	 * tells the server. Works whether the menu was kept off screen or ended up showing.
	 */
	private void closeAuctionMenu() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) return;
		Screen shown = mc.gui.screen();
		if (shown != null && (shown == phantom || isAuctionMenu(shown))) {
			shown.onClose();
		} else if (player.containerMenu != player.inventoryMenu
				&& (phantom != null || player.containerMenu.containerId == containerId)) {
			if (phantom != null) phantom.onClose();
			if (player.containerMenu != player.inventoryMenu) player.closeContainer();
		}
	}

	/** Keeps the menus of the check off screen, like Auto Buy's (see GuiMixin). */
	public boolean onSetScreen(Screen screen) {
		if (screen == null) return false;
		LocalPlayer player = Minecraft.getInstance().player;
		if (phase == Phase.IDLE) {
			// An auction menu right after the check (Donut reopening /ah, or a check that gave up):
			// close it instead of showing it. If its menu isn't in place yet, it opens and the next
			// tick presses Escape on it.
			if (System.currentTimeMillis() < lateMenuUntil && player != null && isAuctionMenu(screen)
					&& screen instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu
					&& player.containerMenu != player.inventoryMenu) {
				player.closeContainer();
				return true;
			}
			return false;
		}
		if (player != null && screen instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu
				&& player.containerMenu != player.inventoryMenu) {
			phantom = screen;
			return true;
		}
		// Anything else (a server prompt, a loading screen...) opens normally; the check carries on.
		// Only a chest menu of the player's own, while the check has none, would end it.
		return false;
	}

	public boolean isHidden(Screen screen) {
		// Also an auction menu that slipped through to the screen: it's never drawn while checking.
		return screen != null && phase != Phase.IDLE && (screen == phantom || isAuctionMenu(screen));
	}

	public void tick(Minecraft mc) {
		LocalPlayer player = mc.player;
		long now = System.currentTimeMillis();
		if (player == null) return;
		if (phase == Phase.IDLE && now < lateMenuUntil && isAuctionMenu(mc.gui.screen())) {
			// One got onto the screen anyway: press Escape on it.
			mc.gui.screen().onClose();
		}
		if (phase == Phase.IDLE) {
			if (checkAt == 0 || now < checkAt) return;
			AutoDonutConfig cfg = AutoDonutConfig.get();
			if (!cfg.autoAuctionEnabled || !ServerContext.isOnDonut()) return;
			if (mc.gui.screen() != null || player.containerMenu != player.inventoryMenu
					|| AutoAuctionController.get().busy() || AutoBuyController.get().busy()) {
				checkAt = now + 1_000;
				return;
			}
			checkAt = 0;
			pages = 0;
			seenPages.clear();
			unsold.clear();
			countUsed = 0;
			countMax = 0;
			player.connection.sendCommand("ah");
			phase = Phase.OPEN_AH;
			phaseUntil = now + STEP_TIMEOUT_MS;
			return;
		}
		if (now > phaseUntil) {
			AutoDonut.LOGGER.warn("[AutoDonut] Couldn't read your auction slots ({}), counting from chat instead", phase);
			if (pages > 0) {
				finish();
			} else if (++tries < 3) {
				checkAt = now + 4_000;
			}
			lateMenuUntil = now + 8_000;
			reset();
			return;
		}
		AbstractContainerMenu menu = player.containerMenu;
		// Follow the menu actually open: a phantom whose menu the server replaced is stale, and a
		// menu that reached the screen (instead of staying hidden) is the one to read and close.
		if (phantom instanceof AbstractContainerScreen<?> pc && pc.getMenu() != player.containerMenu) phantom = null;
		if (mc.gui.screen() instanceof AbstractContainerScreen<?> sc && sc.getMenu() == player.containerMenu
				&& player.containerMenu != player.inventoryMenu) phantom = sc;
		boolean open = menu != player.inventoryMenu && phantom != null;
		switch (phase) {
			case OPEN_AH -> {
				if (!open) return;
				int yours = findSlot(menu, "your items");
				if (yours < 0) return;
				seenTitles.add(title());
				if (mc.gui.screen() instanceof AbstractContainerScreen<?>) {
					seenTitles.add(mc.gui.screen().getTitle().getString().toLowerCase(Locale.ROOT));
				}
				containerId = menu.containerId;
				if (!InventoryActions.leftClick(mc, menu.containerId, yours)) {
					reset();
					return;
				}
				pageSignature = signature(menu);
				phase = Phase.OPEN_YOURS;
				phaseUntil = now + STEP_TIMEOUT_MS;
			}
			case OPEN_YOURS, NEXT_PAGE -> {
				if (!open || !title().contains("your items")) return;
				// Wait until the page's contents arrived (a new menu, or the same one refilled).
				if (menu.containerId == containerId && signature(menu).equals(pageSignature)) return;
				if (listingSlots(menu) <= 0 || menu.getSlot(0).getItem().isEmpty()) return;
				containerId = menu.containerId;
				phase = Phase.READ;
				phaseUntil = now + 400;
			}
			case READ -> {
				// A short pause so every slot of the page has arrived.
				if (now < phaseUntil - 200) return;
				if (!seenPages.add(signature(menu))) {
					// Back on a page already counted (the arrow wraps around): done.
					finish();
					reset();
					return;
				}
				readPage(menu);
				pages++;
				int next = findSlot(menu, "next");
				boolean morePages = pageLocked == 0 && next >= 0 && pages < MAX_PAGES;
				if (!morePages) {
					finish();
					reset();
					return;
				}
				pageSignature = signature(menu);
				if (!InventoryActions.leftClick(mc, menu.containerId, next)) {
					finish();
					reset();
					return;
				}
				phase = Phase.NEXT_PAGE;
				phaseUntil = now + 2_500;
			}
			default -> { }
		}
	}

	private int pageLocked;

	private void readPage(AbstractContainerMenu menu) {
		pageUsed = 0;
		pageFree = 0;
		pageLocked = 0;
		int n = listingSlots(menu);
		for (int i = 0; i < n; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (s.isEmpty()) continue;
			String id = ItemIndex.idOf(s.getItem());
			if (id.endsWith("gray_stained_glass_pane") && !id.contains("light_gray")) pageFree++;
			else if (id.endsWith("red_stained_glass_pane")) pageLocked++;
			else {
				pageUsed++;
				if (notSold(s)) {
					// Donut renames an unsold listing to "Your item was not sold": use the item's own name.
					String name = s.getHoverName().getString();
					if (name.toLowerCase(Locale.ROOT).contains("not sold")) name = s.getItem().getName(s).getString();
					unsold.add(name + (s.getCount() > 1 ? " x" + s.getCount() : ""));
				}
			}
		}
		countUsed += pageUsed;
		countMax += pageUsed + pageFree;
	}

	/** Whether a listing's tooltip says it didn't sell (expired, waiting to be collected). */
	private static boolean notSold(ItemStack s) {
		// Every line of the item's tooltip text: its name plus its lore.
		java.util.List<String> lines = new java.util.ArrayList<>();
		lines.add(s.getHoverName().getString());
		net.minecraft.world.item.component.ItemLore lore = s.get(net.minecraft.core.component.DataComponents.LORE);
		if (lore != null) for (net.minecraft.network.chat.Component line : lore.lines()) lines.add(line.getString());
		AutoDonut.LOGGER.info("[AutoDonut] Your Items listing: {}", String.join(" | ", lines));
		for (String line : lines) {
			String l = line.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
			if (l.contains("not sold") || l.contains("unsold") || l.contains("expired") || l.contains("wasn't sold")
					|| l.contains("didn't sell") || l.contains("did not sell")) return true;
		}
		return false;
	}

	private final java.util.List<String> unsold = new java.util.ArrayList<>();

	private void finish() {
		used = countUsed;
		max = countMax;
		fullReported = false;
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null && !unsold.isEmpty()) {
			boolean one = unsold.size() == 1;
			AutoAuctionController.notifyPlayer(player, (one ? "Your item was not sold:" : "Your items were not sold:")
					+ "\n- " + String.join("\n- ", unsold)
					+ "\nCollect " + (one ? "it" : "them") + " in /ah → Your Items to free " + (one ? "its auction slot." : "their auction slots."));
		}
		AutoDonut.LOGGER.info("[AutoDonut] Auction slots: {} of {} in use", used, max);
	}

	/** The listing area: every slot of the menu except the bottom (button) row. */
	private static int listingSlots(AbstractContainerMenu menu) {
		int container = menu.slots.size() - 36;
		return container - 9;
	}

	private String title() {
		return phantom == null ? "" : phantom.getTitle().getString().toLowerCase(Locale.ROOT);
	}

	private static int findSlot(AbstractContainerMenu menu, String nameContains) {
		int container = menu.slots.size() - 36;
		for (int i = 0; i < container; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (!s.isEmpty() && s.getHoverName().getString().toLowerCase(Locale.ROOT).contains(nameContains)) return i;
		}
		return -1;
	}

	private static String signature(AbstractContainerMenu menu) {
		StringBuilder b = new StringBuilder();
		int container = Math.max(0, menu.slots.size() - 36);
		for (int i = 0; i < container; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			b.append(s.isEmpty() ? "-" : s.getItem().toString() + s.getCount()).append(',');
		}
		return b.toString();
	}
}
