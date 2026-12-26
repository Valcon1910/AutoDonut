package com.autodonut.client.auction;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import java.util.ArrayList;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import com.autodonut.client.Compat;
import com.autodonut.client.Lockdown;
import com.autodonut.client.ServerContext;
import com.autodonut.client.config.AuctionRule;
import com.autodonut.client.config.AutoDonutConfig;
import com.autodonut.client.ui.AutoDonutScreen;

/**
 * Watches the inventory and lists matching items on the auction house, one step per
 * randomised delay: notice item -> select it -> type command -> restore slot -> wait.
 */
public final class AutoAuctionController {
	private static final AutoAuctionController INSTANCE = new AutoAuctionController();
	private static final long HOUR_MS = 60L * 60L * 1000L;
	private static final long FAILURE_PAUSE_MS = 3L * 60L * 1000L;
	private static final long SERVER_REFUSAL_PAUSE_MS = 5L * 60L * 1000L;
	private static final String[] REFUSAL_WORDS = {
			"limit", "maximum", "too many", "cannot", "can't", "not allowed", "invalid", "you must"
	};
	/** Server replies meaning commands are being throttled (lag / rate limit): handled as lag, not a refusal. */
	private static final String[] THROTTLE_WORDS = {
			"too fast", "slow down", "please wait", "cooldown", "try again in", "wait before", "rate limit", "spam"
	};

	/**
	 * Server replies meaning every auction slot is in use. Only clear phrases count: a success
	 * message like "Listed ... (3/45 slots)" used to look like "slots full" and paused Auto
	 * Auction for 10 minutes after a perfectly good listing.
	 */
	private static final String[] SLOT_LIMIT_WORDS = {
			"limit", "maximum", "too many", "no more", "slots are full", "no free", "no available"
	};
	/** Server replies meaning the listing went through. */
	private static final String[] LISTED_WORDS = {
			"you listed", "listed for", "put up for auction", "successfully listed", "have listed", "you've listed",
			"has been listed", "was listed", "now listed", "listed your", "listed an item", "listed x", "item listed",
			"added to the auction"
	};
	/** How long Auto Auction waits for a slot when they're all taken (sales free one sooner). */

	private enum Phase { IDLE, SPLITTING, REACTING, PRE_SEND, AWAIT_CONFIRM, CONFIRMING, HOLDING, LAG_CHECK, RESTORE }

	/** How long the lag check waits for the server to answer a ping. */
	private static final long LAG_CHECK_MS = 3000;
	private long lagCheckSentAt;

	/** Donut SMP's combat tag lasts about 15s; stay paused a little longer after the last sign of combat. */
	private static final long COMBAT_PAUSE_MS = 17_000;

	private final Humanizer humanizer = new Humanizer(new Random());
	private final Deque<Long> recentListings = new ArrayDeque<>();
	private final Map<AuctionRule, Integer> failures = new IdentityHashMap<>();
	private final Map<AuctionRule, Long> rulePausedUntil = new IdentityHashMap<>();

	private Phase phase = Phase.IDLE;
	/** When the current step started; a step running longer than {@link #STEP_TIMEOUT_MS} is abandoned. */
	private long phaseStartedAt;
	private long lastTickAt;
	private static final long CONFIRM_RETRY_MS = 3000;

	/** True while a listing is in progress (not idle / counting down). */
	public boolean busy() {
		return phase != Phase.IDLE;
	}
	/** Latest ping to the server (ms) from the player list, and the moment severe lag was last seen. */
	private int ping;
	private int probeTries, swapRetries, playerPick = -1;
	private long probeSentAt, nextProbeAt;
	private int confirms;
	/** Inventory slot a main-inventory item was moved to the hotbar from (-1 = none). */
	private int moveFrom = -1;
	private boolean inventoryClosed;
	/** Size of the stack a split just made (in {@link #slot}), until the server confirms it; else 0. */
	private int splitMade;
	private int splitRetries;
	/** The slot the player had selected before a batch of listings began; selected again after the last one. */
	private int batchHome = -1;
	private volatile long syncedAt;
	private long laggingUntil;
	private boolean lagging;

	/** Waits stretch with the ping so listings still complete on a slow connection. */
	private float lagScale() {
		return 1f + Math.min(4f, ping / 400f);
	}

	/** True while a Quick Sell is running. */
	public boolean quickSelling() {
		return quickRule != null;
	}

	public boolean lagging() {
		return lagging;
	}

	/**
	 * Severe lag (ping above 1.2s, or the game freezing for more than a second) pauses all
	 * actions until it has been clear for a few seconds, so nothing is half done when packets
	 * get lost and the server never kicks for a flood of delayed clicks.
	 * <p>
	 * Low FPS is deliberately not counted: Minecraft caps itself to 10 FPS while the window is
	 * minimised or the player is AFK, which used to look like lag and stopped Auto Auction (and
	 * Auto Buy) exactly when they are meant to run. Ticks keep running at 20/s regardless, and a
	 * real freeze is still caught by the tick gap.
	 */
	private void updateLag(LocalPlayer player, long now, long rawGap) {
		var info = player.connection.getPlayerInfo(player.getUUID());
		if (info != null) ping = info.getLatency();
		// Every condition keeps the pause going; it lifts only after 4s of smooth running.
		if (now < warmupUntil) {
			// Joining / loading the world freezes and slows the game briefly; ignore it.
		} else if (ping > 1200) lagFor(now, 4000, "Lagging hard (ping " + ping + "ms)");
		else if (rawGap > 1200) lagFor(now, 4000, "Game froze for " + (rawGap / 100) / 10.0 + "s");
		if (!com.autodonut.client.ServerProbe.responding()) lagFor(now, 1000, "Server not responding");
		lagging = now < laggingUntil;
		if (!lagging) lagReason = "";
	}

	private String lagReason = "";

	/** What the current lag is ("Server isn't answering (lag)", ...), or "" when not lagging. */
	public String lagReason() {
		return lagging ? (lagReason.isEmpty() ? "Server lagging" : lagReason) : "";
	}

	private void lagFor(long now, long ms, String reason) {
		laggingUntil = Math.max(laggingUntil, now + ms);
		lagReason = reason;
	}
	private static final long STEP_TIMEOUT_MS = 15_000;

	private void setPhase(Phase next) {
		if ((next == Phase.SPLITTING || next == Phase.PRE_SEND) && phase != Phase.SPLITTING && phase != Phase.PRE_SEND) {
			windowStart = System.currentTimeMillis();
		}
		phase = next;
		phaseStartedAt = System.currentTimeMillis();
	}
	private long phaseUntil;
	private long nextAllowedAt;
	private long pausedUntil;
	private long lastCommandAt;
	/** Last sell command sent and everything the server said right after it (for the failure message). */
	private String sentCommand = "";
	private String serverReply = "";
	/** Titles of screens that opened while waiting for the confirm prompt (for the failure message). */
	private String screensSeen = "";
	private AuctionRule rule;
	private int slot = -1;
	/** How the item is currently "held" for the server: 0 = not, 1 = server-side slot switch, 2 = swapped. */
	private int handMode;
	/** Selected hotbar slot when the item was put in hand. */
	private int heldSlot;
	/** Latest time to keep the item held after confirming while waiting for the server. */
	private long holdUntil;
	private String listedItemId = "";
	private int listedCount;
	private long listedPrice;
	private int listedThisSession;
	private String status = "Disabled";
	/** Confirmation menu currently being handled; hidden from view when confirming in the background. */
	private Screen confirmScreen;
	private long combatUntil;
	/** Nothing is listed right after joining, while the server is still sending menus and messages. */
	private long warmupUntil;
	/** One-off rule for a Quick Sell listing (not saved in the config). */
	private AuctionRule quickRule;
	/** Set when the server reports the listing ("You listed ..."). */
	private boolean serverConfirmed;
	/** Total count per rule item last tick, to notice newly picked-up items. */
	private final java.util.Map<String, Integer> lastCounts = new java.util.HashMap<>();
	/** Pending inventory clicks for splitting a stack: {menuSlot, button}. */
	private final ArrayDeque<int[]> splitClicks = new ArrayDeque<>();
	private int splitTarget = -1;
	private int splitAmount;

	public static AutoAuctionController get() {
		return INSTANCE;
	}

	public String status() {
		return status;
	}

	public int listedThisSession() {
		return listedThisSession;
	}

	/** Listings made in the last rolling hour. */
	public int listedLastHour() {
		long now = System.currentTimeMillis();
		int n = 0;
		for (long t : recentListings) {
			if (now - t <= HOUR_MS) n++;
		}
		return n;
	}

	public boolean isActive() {
		AutoDonutConfig cfg = AutoDonutConfig.get();
		return cfg.autoAuctionEnabled && cfg.hasAuctionItems() && !Lockdown.active() && (!cfg.onlyOnDonut || ServerContext.isOnDonut());
	}

	/** True while this screen is the auction confirm menu being clicked in the background. */
	public boolean isHidden(Screen screen) {
		if (phase != Phase.CONFIRMING && phase != Phase.AWAIT_CONFIRM && phase != Phase.HOLDING) return false;
		// With Auto Auction off nothing is ever hidden, unless the player started a Quick Sell.
		if (!AutoDonutConfig.get().autoAuctionEnabled && quickRule == null) return false;
		return screen != null && screen == confirmScreen && AutoDonutConfig.get().confirmInBackground;
	}

	/**
	 * The confirm menu the server opened for a listing, kept off screen ("phantom"). Opening any
	 * screen makes Minecraft release every held key, which stopped the player mid-walk; a phantom
	 * never becomes the current screen, so walking, looking around and mining carry on while the
	 * listing is confirmed. A chest-style menu still receives its slots through
	 * {@code player.containerMenu}; a dialog is laid out off screen so its buttons can be pressed.
	 */
	private Screen phantom;
	/** Set while a screen of the player's own is being handed back (see {@link #onSetScreen}). */
	private boolean handingBack;
	/** When the item was last put in hand for the server (for the input guard's safety cap). */
	private long inFlightSince;
	/** The input guard never holds the player's actions longer than this, whatever happens. */
	private static final long GUARD_MAX_MS = 6000;

	/**
	 * Called at the start of every set-screen (see GuiMixin). Returns true to keep the screen
	 * from opening because it is the listing's confirm menu, which then becomes the phantom.
	 */
	public boolean onSetScreen(Screen screen) {
		if (handingBack || screen == null || phase != Phase.AWAIT_CONFIRM) return false;
		if (screensSeen.length() < 150 && !(screen instanceof ChatScreen) && !(screen instanceof AutoDonutScreen)) {
			screensSeen += (screensSeen.isEmpty() ? "" : ", ") + "\"" + screen.getTitle().getString() + "\" (" + screen.getClass().getSimpleName() + ")";
		}
		AutoDonutConfig cfg = AutoDonutConfig.get();
		if (!cfg.confirmInBackground || (!cfg.autoAuctionEnabled && quickRule == null)) return false;
		if (screen instanceof AutoDonutScreen || screen instanceof ChatScreen) return false;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) return false;
		if (screen instanceof AbstractContainerScreen<?> container) {
			// Its slots usually arrive just after it opens, so whether it really is the confirm
			// menu is checked on the next ticks (tickAwaitConfirm); anything else is handed back.
			if (container.getMenu() != player.containerMenu || player.containerMenu == player.inventoryMenu) return false;
			phantom = screen;
			return true;
		}
		// A dialog ("Are you sure?" No / Yes): lay it out off screen to read and press its buttons.
		try {
			screen.init(mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
		} catch (RuntimeException e) {
			return false;
		}
		if (!looksLikeSellPrompt(screen)) return false;
		phantom = screen;
		return true;
	}

	/** The menu Auto Auction is answering: the phantom while it is still valid, else the current screen. */
	private Screen view(Minecraft mc) {
		if (phantom instanceof AbstractContainerScreen<?> c) {
			LocalPlayer player = mc.player;
			// The server closed or replaced the menu.
			if (player == null || c.getMenu() != player.containerMenu) phantom = null;
		}
		return phantom != null ? phantom : mc.gui.screen();
	}

	/** Shows a phantom after all (it wasn't the confirm menu, or Auto Auction gave up on it). */
	private void handBack(Minecraft mc) {
		Screen p = phantom;
		phantom = null;
		if (p == null) return;
		if (p instanceof AbstractContainerScreen<?> c && (mc.player == null || c.getMenu() != mc.player.containerMenu)) return;
		handingBack = true;
		try {
			mc.gui.setScreen(p);
		} finally {
			handingBack = false;
		}
	}

	/** Closes a phantom confirm menu the server left open, without ever showing it. */
	private void closePhantom(Minecraft mc) {
		Screen p = phantom;
		phantom = null;
		LocalPlayer player = mc.player;
		if (player != null && p instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu
				&& player.containerMenu != player.inventoryMenu) {
			player.closeContainer();
		}
	}

	/**
	 * True from the moment the sell command is sent until the item is handed back. Meanwhile the
	 * player's hotbar choice must not reach the server (it would make Donut sell whatever they
	 * switched to) and clicks must not use the item being listed, so the game's key actions
	 * (attack, use, drop, hotbar keys, inventory...) are held back for that moment and run right
	 * after; movement and the camera are never touched. See MinecraftMixin / MultiPlayerGameModeMixin.
	 */
	public boolean freezingMovement() {
		boolean window = phase == Phase.SPLITTING || phase == Phase.PRE_SEND || phase == Phase.AWAIT_CONFIRM
				|| phase == Phase.CONFIRMING || phase == Phase.HOLDING || phase == Phase.LAG_CHECK
				|| (phase == Phase.RESTORE && (handMode != 0 || phantom != null));
		return window && System.currentTimeMillis() - windowStart < 8000;
	}

	/** When the current listing's no-movement window began. */
	private long windowStart;

	/** Standing still enough for Donut's anti-cheat: no horizontal speed, feet on the ground (or swimming / flying). */
	private static boolean settled(LocalPlayer player) {
		var v = player.getDeltaMovement();
		boolean grounded = player.onGround() || player.isInWater() || player.getAbilities().flying;
		return grounded && v.x * v.x + v.z * v.z < 0.0004;
	}

	/**
	 * Movement is held from the start of the window (see KeyboardInputMixin); inventory clicks and
	 * the command wait until the player has actually come to a stop, or 3s at most.
	 */
	private boolean settle(LocalPlayer player, long now) {
		if (settled(player) || now - phaseUntil > 3000) return true;
		phaseStartedAt += 50;
		status = "Stopping for a moment to list";
		return false;
	}

	/** Last moment the player was moving (for "Wait until still"). */
	private long lastMovedAt;

	private static boolean moving(Minecraft mc, LocalPlayer player) {
		var o = mc.options;
		if (o.keyUp.isDown() || o.keyDown.isDown() || o.keyLeft.isDown() || o.keyRight.isDown() || o.keyJump.isDown()) return true;
		var v = player.getDeltaMovement();
		return v.x * v.x + v.z * v.z > 0.003;
	}

	public boolean guardingInput() {
		boolean inFlight = phase == Phase.AWAIT_CONFIRM || phase == Phase.CONFIRMING || phase == Phase.HOLDING
				|| phase == Phase.LAG_CHECK || ((phase == Phase.RESTORE || phase == Phase.PRE_SEND) && handMode != 0);
		return inFlight && System.currentTimeMillis() - inFlightSince < GUARD_MAX_MS;
	}

	/** True while Donut's combat timer is running. */
	public boolean inCombat() {
		return System.currentTimeMillis() < combatUntil;
	}

	/**
	 * Lists one stack right away at the given total price (Quick Sell), using the same
	 * background hand handling and auto-confirm as Auto Auction.
	 */
	public void quickList(int inventorySlot, ItemStack stack, long totalPrice) {
		MarketWatch.get().stop(true);
		reset();
		AuctionRule r = new AuctionRule();
		r.items.add(ItemIndex.idOf(stack.getItem()));
		r.priceText = Long.toString(totalPrice);
		r.pricePerItem = false;
		r.mode = com.autodonut.client.config.QuantityMode.EXACTLY;
		r.amount = stack.getCount();
		r.enabled = true;
		quickRule = r;
		rule = r;
		slot = inventorySlot;
		// REACTING moves a main-inventory stack into a free hotbar slot first if needed.
		setPhase(Phase.REACTING);
		phaseUntil = System.currentTimeMillis();
		status = "Quick selling";
	}

	/**
	 * Timers keep running, but nothing is done: when the next action becomes due it waits
	 * ("queued") until the reason is gone. The step watchdog is held back meanwhile.
	 */
	private void queue(String until, long now, long sinceLastTick) {
		phaseStartedAt += sinceLastTick;
		if (phase == Phase.IDLE && now < nextAllowedAt) {
			status = "Next listing in " + seconds(nextAllowedAt - now) + ", then waits until " + until;
		} else if (phase != Phase.IDLE && now < phaseUntil) {
			status = "Working, waits until " + until;
		} else {
			status = "Queued until " + until;
		}
	}

	/** "Continue now" key: force-resets every timer and every paused / disabled item. */
	public void skipWait() {
		long now = System.currentTimeMillis();
		nextAllowedAt = now;
		if (phase == Phase.REACTING || phase == Phase.SPLITTING || phase == Phase.PRE_SEND) phaseUntil = now;
		pausedUntil = 0;
		combatUntil = 0;
		warmupUntil = 0;
		laggingUntil = 0;
		lagging = false;
		failures.clear();
		rulePausedUntil.clear();
		status = "Timers reset";
		com.autodonut.client.ui.UiSounds.click();
	}

	public void reset() {
		restoreHand();
		closePhantom(Minecraft.getInstance());
		confirmScreen = null;
		quickRule = null;
		splitClicks.clear();
		splitTarget = -1;
		setPhase(Phase.IDLE);
		rule = null;
		slot = -1;
		moveFrom = -1;
		splitMade = 0;
	}

	/** Called when a world is joined. */
	public void onJoin() {
		warmupUntil = System.currentTimeMillis() + 10_000;
		// Loading the world stalls the game; that isn't lag.
		lastTickAt = 0;
		laggingUntil = 0;
		lagging = false;
	}

	public void onDisconnect() {
		reset();
		combatUntil = 0;
		pausedUntil = 0;
		nextAllowedAt = 0;
		failures.clear();
		rulePausedUntil.clear();
		notes.clear();
	}

	public void tick(Minecraft mc) {
		long now = System.currentTimeMillis();
		AutoDonutConfig cfg = AutoDonutConfig.get();
		LocalPlayer player = mc.player;

		if (player == null || mc.gameMode == null) {
			reset();
			lastTickAt = 0;
			status = "Not in a world";
			return;
		}
		long rawGap = lastTickAt == 0 ? 0 : now - lastTickAt;
		long sinceLastTick = Math.min(1000, rawGap);
		lastTickAt = now;
		updateLag(player, now, rawGap);
		if (lagging && quickRule == null && phase != Phase.AWAIT_CONFIRM && phase != Phase.CONFIRMING && phase != Phase.HOLDING
				&& phase != Phase.LAG_CHECK) {
			queue("the lag clears (ping " + ping + "ms)", now, sinceLastTick);
			// Never leave an item "held" while waiting out lag.
			if (phase == Phase.RESTORE) restoreHand();
			status = "Server not responding (Lag)";
			return;
		}
		boolean panelOpen = mc.gui.screen() instanceof AutoDonutScreen;
		boolean midPrompt = phase == Phase.AWAIT_CONFIRM || phase == Phase.CONFIRMING || phase == Phase.HOLDING
				|| phase == Phase.LAG_CHECK;
		if (panelOpen && cfg.pauseInPanel && quickRule == null && !midPrompt) {
			queue("you close AutoDonut", now, sinceLastTick);
			return;
		}
		if (phase != Phase.IDLE && now - phaseStartedAt > STEP_TIMEOUT_MS * lagScale()) {
			// Watchdog: a step that never finished (no prompt, no server answer) is dropped so
			// Auto Auction can never stay stuck; hand and slot are put back by reset().
			reset();
			nextAllowedAt = now + humanizer.between(2000, 5000);
			status = "Retrying shortly";
			return;
		}
		if (Lockdown.active()) {
			reset();
			status = "Offline (safety lockdown)";
			return;
		}
		if (com.autodonut.client.ui.BootOverlay.booting()) {
			status = "Booting up";
			return;
		}
		if (quickRule == null && now < warmupUntil) {
			status = "Starting up";
			return;
		}
		if (quickRule == null && cfg.rules.stream().noneMatch(AuctionRule::isComplete)) {
			reset();
			status = "No items set up";
			return;
		}
		if (!cfg.autoAuctionEnabled && quickRule == null) {
			reset();
			status = "Disabled";
			return;
		}
		if (cfg.onlyOnDonut && !ServerContext.isOnDonut()) {
			reset();
			status = "Waiting for Donut SMP";
			return;
		}
		if (now < combatUntil) {
			// A prompt being answered is dropped (it becomes visible again and the hand is put
			// back); anything else keeps counting down and waits until combat is over.
			if (phase == Phase.AWAIT_CONFIRM || phase == Phase.CONFIRMING || phase == Phase.HOLDING || confirmScreen != null) reset();
			queue("combat ends (" + seconds(combatUntil - now) + ")", now, sinceLastTick);
			return;
		}
		if (now < pausedUntil && quickRule == null) {
			status = "Paused for " + seconds(pausedUntil - now);
			return;
		}
		if (quickRule == null && phase == Phase.IDLE && AuctionSlots.get().pending()) {
			status = "Checking your auction slots";
			return;
		}
		if (quickRule == null && phase == Phase.IDLE && AuctionSlots.get().full()) {
			AuctionSlots s = AuctionSlots.get();
			status = "Auction slots used";
			return;
		}
		if (phase == Phase.AWAIT_CONFIRM) {
			tickAwaitConfirm(mc, now);
			return;
		}
		if (phase == Phase.CONFIRMING) {
			tickConfirming(mc, player, now);
			return;
		}
		if (phase == Phase.LAG_CHECK) {
			tickLagCheck(now);
			return;
		}
		if (phase == Phase.HOLDING) {
			tickHolding(now);
			return;
		}
		Screen open = mc.gui.screen();
		boolean otherMenuOpen = open != null && !(open instanceof AutoDonutScreen) && open != confirmScreen
				&& !(open instanceof com.autodonut.client.ui.QuickSellScreen);
		if (cfg.pauseInMenus && otherMenuOpen && quickRule == null && phase != Phase.RESTORE) {
			// Freeze: every timer stands still while a chest or menu is open and resumes where it
			// left off once it closes, so playing normally never races a listing.
			nextAllowedAt += sinceLastTick;
			phaseUntil += sinceLastTick;
			phaseStartedAt += sinceLastTick;
			status = "Frozen while a menu is open";
			return;
		}
		while (!recentListings.isEmpty() && now - recentListings.peekFirst() > HOUR_MS) {
			recentListings.pollFirst();
		}

		switch (phase) {
			case IDLE -> tickIdle(player, cfg, now);
			case SPLITTING -> tickSplitting(mc, player, now);
			case REACTING -> tickReacting(mc, player, now);
			case PRE_SEND -> tickPreSend(player, cfg, now);
			case RESTORE -> tickRestore(mc, player, cfg, now);
			default -> { }
		}
	}

	private void tickIdle(LocalPlayer player, AutoDonutConfig cfg, long now) {
		Inventory inv = player.getInventory();
		if (pickedUpNewItem(inv, cfg)) {
			// A new matching item arrived: check it after a short reaction instead of waiting out the full delay.
			long soon = Math.max(lastCommandAt + 1500, now + Math.round(humanizer.reaction(cfg.maxReactionSeconds) * cfg.speedFactor()));
			nextAllowedAt = Math.min(nextAllowedAt, soon);
		}
		if (now < nextAllowedAt) {
			status = "Next listing in " + seconds(nextAllowedAt - now);
			return;
		}
		if (moving(Minecraft.getInstance(), player)) lastMovedAt = now;
		if (cfg.auctionWaitStill && now - lastMovedAt < 600) {
			// Only worth saying when there's something to list.
			status = hasMoreToList(inv, cfg, now) ? "Waiting until you stand still" : "Watching inventory";
			return;
		}
		if (com.autodonut.client.flow.FlowRunner.get().busy()) {
			status = "Ready, waiting for your flow";
			return;
		}
		if (AutoBuyController.get().busy()) {
			// Never start a listing while Auto Buy has the auction menu open.
			status = "Ready, waiting for Auto Buy";
			return;
		}
		if (MarketWatch.get().busy()) {
			status = MarketWatch.get().status();
			return;
		}
		Job job = nextJob(inv, cfg, now);
		if (job == null) {
			String checking = MarketWatch.get().status();
			status = checking.isEmpty() ? "Watching inventory" : checking;
			return;
		}
		String name = inv.getItem(job.slot()).getHoverName().getString();
		switch (job.kind()) {
			case LIST -> {
				rule = job.rule();
				slot = job.slot();
				setPhase(Phase.REACTING);
				phaseUntil = now + Math.round(humanizer.reaction(cfg.maxReactionSeconds) * cfg.speedFactor());
				status = "Found " + name;
			}
			case SPLIT -> {
				startSplit(job.rule(), job.slot(), job.other(), job.amount(), inv.getItem(job.slot()).getCount(), now);
				status = "Splitting " + job.amount() + " " + name;
			}
			case MERGE -> {
				if (++merges > MAX_MERGES) {
					// The server keeps undoing it: leave this item alone for a while.
					merges = 0;
					rulePausedUntil.put(job.rule(), now + FAILURE_PAUSE_MS);
					note(job.rule(), "Merging paused", "The server kept undoing it", 2);
					return;
				}
				startMerge(job.rule(), inv, job.slot(), job.other(), now);
				status = "Merging stacks of " + name;
				note(job.rule(), "Merging stacks", "", 1);
			}
		}
	}

	private enum JobKind { LIST, SPLIT, MERGE }

	/** The next thing to do: list {@code slot}, split {@code amount} off it, or merge {@code other} into it. */
	private record Job(JobKind kind, AuctionRule rule, int slot, int other, int amount) { }

	private static final int MAX_MERGES = 40;
	private int merges;

	/** What the auction desk shows for an item. Tone: 0 = plain, 1 = working, 2 = held back, 3 = listed. */
	public record Note(String text, String detail, int tone) { }

	private final Map<AuctionRule, Note> notes = new IdentityHashMap<>();

	public Note note(AuctionRule r) {
		return notes.get(r);
	}

	private void note(AuctionRule r, String text, String detail, int tone) {
		notes.put(r, new Note(text, detail, tone));
	}

	/** Goes through the items in the order of the list, so the top one gets the next free slot. */
	private Job nextJob(Inventory inv, AutoDonutConfig cfg, long now) {
		int scanEnd = cfg.inventoryItems == 1 ? 9 : 36;
		int empty = emptySlot(inv, cfg);
		boolean canClick = Minecraft.getInstance().player.containerMenu == Minecraft.getInstance().player.inventoryMenu;
		for (AuctionRule r : cfg.rules) {
			if (!r.enabled || !r.isComplete()) continue;
			Long until = rulePausedUntil.get(r);
			if (until != null && now < until) continue;
			for (int i = 0; i < scanEnd; i++) {
				ItemStack s = inv.getItem(i);
				if (!s.isEmpty() && r.matches(ItemIndex.idOf(s.getItem()), ItemIndex.tagsOf(s), s.getCount()) && priceFor(r, s, s.getCount()) > 0) {
					return new Job(JobKind.LIST, r, i, -1, 0);
				}
			}
			if (!canClick) continue;
			for (int i = 0; empty >= 0 && i < scanEnd; i++) {
				ItemStack s = inv.getItem(i);
				if (s.isEmpty()) continue;
				int want = r.splitAmount(ItemIndex.idOf(s.getItem()), ItemIndex.tagsOf(s), s.getCount());
				if (want > 0 && priceFor(r, s, want) > 0) return new Job(JobKind.SPLIT, r, i, empty, want);
			}
			Job merge = cfg.mergeStacks ? mergeJob(inv, r, scanEnd) : null;
			if (merge != null) return merge;
		}
		return null;
	}

	/** Part stacks that together reach the amount to sell: the two largest are joined first. */
	private Job mergeJob(Inventory inv, AuctionRule r, int scanEnd) {
		int need = r.leastAmount();
		for (int i = 0; i < scanEnd; i++) {
			ItemStack a = inv.getItem(i);
			if (a.isEmpty() || a.getCount() >= need || need > a.getMaxStackSize()
					|| !r.itemMatches(ItemIndex.idOf(a.getItem()), ItemIndex.tagsOf(a))) continue;
			int total = 0;
			int first = -1;
			int second = -1;
			for (int j = 0; j < scanEnd; j++) {
				ItemStack b = inv.getItem(j);
				if (!ItemStack.isSameItemSameComponents(a, b) || b.getCount() >= need) continue;
				total += b.getCount();
				if (first < 0 || b.getCount() > inv.getItem(first).getCount()) {
					second = first;
					first = j;
				} else if (second < 0 || b.getCount() > inv.getItem(second).getCount()) {
					second = j;
				}
			}
			if (total >= need && second >= 0 && priceFor(r, a, need) > 0) return new Job(JobKind.MERGE, r, first, second, 0);
		}
		return null;
	}

	/** The total to list {@code count} of this item for, or -1 while it shouldn't be listed (yet). */
	private long priceFor(AuctionRule r, ItemStack stack, int count) {
		if (r == quickRule || r.priceMode == com.autodonut.client.config.PriceMode.FIXED) return r.totalPrice(count);
		MarketPrices.Quote q = MarketWatch.get().quote(stack);
		if (q == null) {
			note(r, "Checking the price", "", 1);
			return -1;
		}
		long total = MarketPrices.total(r.priceMode, r.undercutTenths, q, count);
		if (total < 0) {
			note(r, "Held back", "Nobody else sells it", 2);
			return -1;
		}
		if (total < r.floorFor(count)) {
			note(r, "Held back", "Market: $" + com.autodonut.client.config.PriceFormat.format(total), 2);
			return -1;
		}
		return total;
	}

	/** Whether there is anything left to list, split or merge right now. */
	private boolean hasMoreToList(Inventory inv, AutoDonutConfig cfg, long now) {
		return nextJob(inv, cfg, now) != null;
	}

	/** True when the total count of items matching any rule went up since the last check. */
	private boolean pickedUpNewItem(Inventory inv, AutoDonutConfig cfg) {
		java.util.Map<String, Integer> counts = new java.util.HashMap<>();
		for (int r = 0; r < cfg.rules.size(); r++) {
			AuctionRule rule = cfg.rules.get(r);
			if (!rule.enabled || !rule.hasItems()) continue;
			int total = 0;
			for (int i = 0; i < 36; i++) {
				ItemStack stack = inv.getItem(i);
				if (!stack.isEmpty() && rule.itemMatches(ItemIndex.idOf(stack.getItem()), ItemIndex.tagsOf(stack))) total += stack.getCount();
			}
			counts.put(Integer.toString(r), total);
		}
		boolean increased = false;
		for (var e : counts.entrySet()) {
			Integer before = lastCounts.get(e.getKey());
			if (before != null && e.getValue() > before) increased = true;
		}
		lastCounts.clear();
		lastCounts.putAll(counts);
		return increased;
	}

	/** An empty main-inventory slot (the hotbar is left alone), or -1. */
	private static int emptySlot(Inventory inv, AutoDonutConfig cfg) {
		// Split straight into an empty hotbar slot (the held one first), so the split stack is
		// ready to list without another move. Only with a full hotbar does it go to the inventory,
		// and then the usual move brings it to the hotbar before /ah.
		int hotbar = inv.getItem(inv.getSelectedSlot()).isEmpty() ? inv.getSelectedSlot() : freeHotbarSlot(inv);
		if (hotbar >= 0 || cfg.inventoryItems == 1) return hotbar;
		for (int i = 9; i < 36; i++) {
			if (inv.getItem(i).isEmpty()) return i;
		}
		return -1;
	}

	/** An empty hotbar slot that isn't the selected one (the selected slot is never touched), or -1. */
	private static int freeHotbarSlot(Inventory inv) {
		int sel = inv.getSelectedSlot();
		for (int i = 0; i < 9; i++) {
			if (i != sel && inv.getItem(i).isEmpty()) return i;
		}
		return -1;
	}

	/** Inventory index (0-35) to the slot number in the player's inventory menu. */
	private static int menuSlot(int inventoryIndex) {
		return inventoryIndex < 9 ? 36 + inventoryIndex : inventoryIndex;
	}

	/**
	 * Splits {@code amount} items off a stack the same way a player would: pick the stack up,
	 * right-click one item at a time into the empty slot, then put the rest back.
	 */
	private void startSplit(AuctionRule r, int from, int to, int amount, int count, long now) {
		rule = r;
		splitTarget = to;
		splitAmount = amount;
		splitClicks.clear();
		int src = menuSlot(from);
		int dst = menuSlot(to);
		if (amount * 2 == count) {
			// Exactly half: right-click picks up half in one go.
			splitClicks.add(new int[]{src, 1});
			splitClicks.add(new int[]{dst, 0});
		} else {
			splitClicks.add(new int[]{src, 0});
			for (int i = 0; i < amount; i++) splitClicks.add(new int[]{dst, 1});
			splitClicks.add(new int[]{src, 0});
		}
		setPhase(Phase.SPLITTING);
		phaseUntil = now + Math.round(humanizer.reaction(AutoDonutConfig.get().maxReactionSeconds) * AutoDonutConfig.get().speedFactor());
	}

	/** Joins two part stacks: pick one up, put it on the other, put back what didn't fit. */
	private void startMerge(AuctionRule r, Inventory inv, int into, int from, long now) {
		int sum = inv.getItem(into).getCount() + inv.getItem(from).getCount();
		int most = inv.getItem(into).getMaxStackSize();
		rule = r;
		splitTarget = into;
		splitAmount = Math.min(sum, most);
		splitClicks.clear();
		splitClicks.add(new int[]{menuSlot(from), 0});
		splitClicks.add(new int[]{menuSlot(into), 0});
		if (sum > most) splitClicks.add(new int[]{menuSlot(from), 0});
		setPhase(Phase.SPLITTING);
		phaseUntil = now + Math.round(humanizer.reaction(AutoDonutConfig.get().maxReactionSeconds) * AutoDonutConfig.get().speedFactor());
	}

	private void tickSplitting(Minecraft mc, LocalPlayer player, long now) {
		if (now < phaseUntil) return;
		if (!settle(player, now)) return;
		if (!clearStaleMenu(player)) {
			reset();
			return;
		}
		// A few clicks per tick, like fast right-clicking.
		int burst = 1 + (int) (Math.random() * 3);
		for (int i = 0; i < burst && !splitClicks.isEmpty(); i++) {
			int[] click = splitClicks.poll();
			if (!InventoryActions.click(mc, player.inventoryMenu.containerId, click[0], click[1])) {
				fail("Couldn't split the stack");
				return;
			}
		}
		if (!splitClicks.isEmpty()) {
			phaseUntil = now + Math.round(humanizer.between(40, 110) * AutoDonutConfig.get().speedFactor());
			return;
		}
		ItemStack made = player.getInventory().getItem(splitTarget);
		if (made.getCount() != splitAmount || !stillMatches(made)) {
			reset();
			return;
		}
		slot = splitTarget;
		splitTarget = -1;
		// The split was inventory clicks, same as a move: confirm it with the server and close the
		// inventory before /ah, or Donut ignores the command.
		splitMade = splitAmount;
		inventoryClosed = false;
		probeSentAt = 0;
		probeTries = 0;
		confirms = 0;
		nextProbeAt = now + Math.max(150, Math.min(2_000, ping * 2L + Math.round(120 * AutoDonutConfig.get().speedFactor())));
		setPhase(Phase.REACTING);
		phaseUntil = now + Math.round(humanizer.handling() * AutoDonutConfig.get().speedFactor());
	}

	/** Whether the split stack is still what the split made. */
	private boolean splitStuck(LocalPlayer player) {
		ItemStack s = player.getInventory().getItem(slot);
		return s.getCount() == splitMade && stillMatches(s);
	}

	/** The server undid the split (lag): start over from scanning, a few times at most. */
	private void splitUndone(long now) {
		if (splitRetries++ >= 3) {
			splitRetries = 0;
			fail("The server kept undoing the split (lag), so nothing was listed");
			return;
		}
		com.autodonut.AutoDonut.LOGGER.warn("[AutoDonut] Server undid the split in slot {}; retrying", slot);
		reset();
		nextAllowedAt = now + Math.round(humanizer.between(600, 1200) * AutoDonutConfig.get().speedFactor());
		status = "The server undid the split (lag), retrying";
	}

	private void tickReacting(Minecraft mc, LocalPlayer player, long now) {
		if (now < phaseUntil) return;
		Inventory inv = player.getInventory();
		if (!stillMatches(inv.getItem(slot))) {
			reset();
			return;
		}
		setPhase(Phase.PRE_SEND);
		swapRetries = 0;
		if (batchHome < 0) batchHome = player.getInventory().getSelectedSlot();
		phaseUntil = now + Math.round(humanizer.handling() * AutoDonutConfig.get().speedFactor());
		status = "Preparing listing";
	}

	/**
	 * Makes the server see {@link #slot}'s item as the held item, without the player seeing
	 * anything: a hotbar item is "selected" only on the server (the client's selection never
	 * changes); a main-inventory item is swapped into the held slot, which {@link #restoreHand}
	 * undoes in the same tick or right after the server answers.
	 */
	private boolean putInHand(LocalPlayer player) {
		if (handMode != 0) return true; // already held
		Inventory inv = player.getInventory();
		heldSlot = inv.getSelectedSlot();
		if (slot == heldSlot) {
			handMode = 0;
			return true;
		}
		if (Inventory.isHotbarSlot(slot)) {
			// A hotbar item is selected for real, exactly like pressing its number key.
			selectSlot(player, slot);
			handMode = 3;
			return true;
		}
		// Swap the item into the selected slot for real (like hovering it and pressing that slot's
		// number key) and swap it back afterwards. Donut ignored a server-only slot switch, so only
		// the item already in hand ever got listed ("waiting for confirmation", nothing appearing).
		// A swap works for any inventory slot, hotbar or not.
		if (!clearStaleMenu(player)) return false;
		// Make sure the server holds the same hotbar slot the client shows. Key handling is paused
		// while a listing runs, so a scroll just before could leave the server on another slot and
		// /ah would list whatever (or nothing) was there.
		selectSlot(player, heldSlot);
		if (!InventoryActions.swap(Minecraft.getInstance(), menuSlot(slot), heldSlot)) return false;
		handMode = 2;
		return true;
	}

	/** Selects a hotbar slot and tells the server right away, keeping the game's own record in step. */
	private static void selectSlot(LocalPlayer player, int hotbar) {
		player.getInventory().setSelectedSlot(hotbar);
		player.connection.send(new ServerboundSetCarriedItemPacket(hotbar));
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode != null) ((com.autodonut.mixin.client.MultiPlayerGameModeAccessor) mc.gameMode).autodonut$setCarriedIndex(hotbar);
	}

	/** After the last listing of a batch: select the slot the player had before it began. */
	private void returnHome(LocalPlayer player) {
		int home = batchHome;
		batchHome = -1;
		if (home >= 0 && home != player.getInventory().getSelectedSlot()) selectSlot(player, home);
	}

	private void restoreHand() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player != null) {
			if (handMode == 3 || handMode == 0) {
				// Stay on this slot: the next item of the batch is selected from here, and the
				// player's own slot comes back once the batch is done (see returnHome).
				// If the player scrolled meanwhile, their choice wins and the batch won't override it.
				int current = player.getInventory().getSelectedSlot();
				if (current != slot) {
					batchHome = -1;
					selectSlot(player, current);
				}
			} else if (handMode == 1) {
				// Tell the server about the slot the player actually has selected (they may have scrolled).
				player.connection.send(new ServerboundSetCarriedItemPacket(player.getInventory().getSelectedSlot()));
			} else if (handMode == 2) {
				// Swaps only work in the player's own inventory: close a confirm menu still open first.
				if (player.containerMenu != player.inventoryMenu) {
					phantom = null;
					player.closeContainer();
				}
				if (!InventoryActions.swap(mc, menuSlot(slot), heldSlot)) {
					com.autodonut.AutoDonut.LOGGER.warn("Couldn't swap the listed item's slot back");
				}
				if (playerPick >= 0 && playerPick != player.getInventory().getSelectedSlot()) {
					batchHome = -1;
					selectSlot(player, playerPick);
				}
			}
		}
		handMode = 0;
		playerPick = -1;
	}

	/** The stack the server will treat as held while {@link #putInHand} is in effect. */
	private ItemStack sourceStack(LocalPlayer player) {
		return player.getInventory().getItem(handMode == 2 ? heldSlot : slot);
	}

	private void tickPreSend(LocalPlayer player, AutoDonutConfig cfg, long now) {
		if (now < phaseUntil) return;
		if (!settle(player, now)) return;
		ItemStack held = sourceStack(player);
		if (held.isEmpty() || !stillMatches(held)) {
			reset();
			return;
		}
		held = held.copy();
		if (slot != player.getInventory().getSelectedSlot() && player.isUsingItem()) {
			// Switching the server's held slot would cut off eating, blocking or drawing a bow:
			// wait for the player to finish, then list right away.
			phaseUntil = now + 100;
			phaseStartedAt += 50;
			status = "Waits until you finish using an item";
			return;
		}
		if (handMode == 0 && slot != player.getInventory().getSelectedSlot() && !Inventory.isHotbarSlot(slot)
				&& (!settled(player) || player.isSprinting())) {
			// Donut's anti-cheat undoes an inventory click made while moving or sprinting (the
			// item snaps back), so a swap waits for a real stop: no giving up after 3s here.
			if (player.isSprinting()) player.setSprinting(false);
			if (now - phaseStartedAt > 8_000) {
				reset();
				nextAllowedAt = now + humanizer.between(1500, 3000);
				status = "Waiting for you to stand still";
				return;
			}
			phaseUntil = now + 50;
			status = "Stopping for a moment to list";
			return;
		}
		if (handMode == 0 && moveFrom < 0 && !Inventory.isHotbarSlot(slot)) {
			// Step 1 for a main-inventory item: move it into the hotbar, exactly like hovering it
			// and pressing a number key. From there it's listed like any hotbar item (step 2),
			// which is the path that works on Donut. It isn't moved back afterwards.
			if (!clearStaleMenu(player)) {
				fail("Close the open menu to let Auto Auction list from your inventory");
				return;
			}
			int target = hotbarTarget(player.getInventory());
			if (!InventoryActions.swap(Minecraft.getInstance(), menuSlot(slot), target)) {
				fail("Couldn't move the item to your hotbar");
				return;
			}
			moveFrom = slot;
			slot = target;
			inventoryClosed = false;
			probeSentAt = 0;
			probeTries = 0;
			confirms = 0;
			// One round trip before asking the server, so the move has been handled by then.
			nextProbeAt = now + Math.max(150, Math.min(2_000, ping * 2L + Math.round(120 * cfg.speedFactor())));
			phaseUntil = now + 50;
			status = "Moving the item to your hotbar";
			return;
		}
		if (handMode == 0 && (moveFrom >= 0 || splitMade > 0) && confirms < 1) {
			// Make sure the move stuck: ask the server for its own copy of the inventory.
			if (probeSentAt != 0 && syncedAt > probeSentAt) {
				if (moveFrom >= 0 && !movedIntoHotbar(player)) {
					moveUndone(player, now);
					return;
				}
				if (moveFrom < 0 && !splitStuck(player)) {
					splitUndone(now);
					return;
				}
				confirms++;
				probeSentAt = 0;
			} else {
				if (probeSentAt == 0 && now < nextProbeAt) {
					phaseUntil = now + 50;
					return;
				}
				if (probeSentAt == 0 || now - probeSentAt > Math.min(3_000, ping * 2L + 700)) {
					if (probeTries++ >= 4) {
						fail("The server never confirmed your inventory, so nothing was listed");
						return;
					}
					if (!player.containerMenu.getCarried().isEmpty() || player.containerMenu != player.inventoryMenu) {
						fail("Couldn't check the item with the server");
						return;
					}
					probeSentAt = now;
					InventoryActions.requestFullSync(player);
				}
				phaseUntil = now + 50;
				return;
			}
		}
		if (handMode == 0 && moveFrom >= 0 && !movedIntoHotbar(player)) {
			moveUndone(player, now);
			return;
		}
		if (handMode == 0 && moveFrom < 0 && splitMade > 0 && !splitStuck(player)) {
			splitUndone(now);
			return;
		}
		if (handMode == 0 && (moveFrom >= 0 || splitMade > 0) && !inventoryClosed) {
			// Inventory clicks make the server treat the inventory as open until it's closed, and
			// Donut ignores /ah while it thinks so (no reply at all). A player always closes the
			// inventory (E) before typing a command, so send that close, then wait a moment.
			player.connection.send(new net.minecraft.network.protocol.game.ServerboundContainerClosePacket(player.inventoryMenu.containerId));
			inventoryClosed = true;
			phaseUntil = now + Math.round(humanizer.between(120, 300) * cfg.speedFactor());
			status = "Closing the inventory";
			return;
		}
		if (handMode == 0 && slot != player.getInventory().getSelectedSlot()) {
			// Step 2: select the item's hotbar slot for real, give the server a moment, then /ah.
			if (!putInHand(player)) {
				fail("Couldn't prepare the item for listing");
				return;
			}
			phaseUntil = now + Math.round(humanizer.between(180, 380) * cfg.speedFactor());
			status = "Holding the item";
			return;
		}
		if (!stillMatches(sourceStack(player))) {
			fail("The item moved before it could be listed");
			return;
		}
		held = sourceStack(player).copy();
		long total = priceFor(rule, held, held.getCount());
		if (total <= 0) {
			// The market price ran out while the item was being prepared: check it again first.
			reset();
			return;
		}
		listedPrice = total;
		String command = cfg.sellCommand.replace("{price}", Long.toString(total)).trim();
		if (command.startsWith("/")) command = command.substring(1);

		listedItemId = ItemIndex.idOf(held.getItem());
		listedCount = held.getCount();
		lastCommandAt = now;
		inFlightSince = now;
		serverReply = "";
		screensSeen = "";
		sentCommand = command;
		player.connection.sendCommand(command);

		serverConfirmed = false;
		if (cfg.autoConfirm) {
			// Keep the item held: Donut runs commands a moment after receiving them, so putting it
			// back now would make it see an empty hand. It's restored once Donut has answered.
			setPhase(Phase.AWAIT_CONFIRM);
			phaseUntil = now + Math.round(CONFIRM_RETRY_MS * lagScale());
			status = cfg.donutNoConfirm ? "Listing (no confirm screen)" : "Waiting for confirmation";
		} else {
			setPhase(Phase.RESTORE);
			phaseUntil = now + humanizer.between(700, 1600);
			status = "Listed, waiting";
		}
	}

	private void tickAwaitConfirm(Minecraft mc, long now) {
		Screen screen = view(mc);
		if (screen != null && screen == phantom && !looksLikeSellPrompt(screen) && now - phaseStartedAt > 1500) {
			// A menu opened that never turned into a sell prompt: it's not ours, show it.
			handBack(mc);
			screen = mc.gui.screen();
		}
		if (screen != null && !(screen instanceof AutoDonutScreen) && !(screen instanceof ChatScreen) && looksLikeSellPrompt(screen)) {
			setNoConfirm(false);
			confirmScreen = screen;
			setPhase(Phase.CONFIRMING);
			// A visible prompt gets a human-like pause. A hidden one is answered right away: while
			// any screen is open the game ignores movement and keys, so it must close quickly.
			// A phantom is never seen, so it is answered as fast as a visible one would be after a glance.
			phaseUntil = screen == phantom || (AutoDonutConfig.get().confirmInBackground && AutoDonutConfig.get().instantBackgroundConfirm)
					? now + humanizer.between(40, 110)
					: now + Math.round(humanizer.between(300, 850) * AutoDonutConfig.get().speedFactor());
			status = "Confirming listing";
		} else if (serverConfirmed || (now - phaseStartedAt > 1500 && phantom == null && mc.player != null && !stillMatches(sourceStack(mc.player)))) {
			// Listed with no confirm screen at all: Donut's "Auction Quick Sell" setting is on. Move
			// on right away instead of waiting for a prompt that never comes; a prompt showing up
			// again later is answered as usual.
			setNoConfirm(true);
			setPhase(Phase.RESTORE);
			phaseUntil = now + humanizer.between(150, 400);
		} else if (now > phaseUntil) {
			LocalPlayer player = mc.player;
			boolean itemStillThere = player != null && !serverConfirmed && stillMatches(sourceStack(player));
			if (itemStillThere) {
				// No prompt and nothing listed: check whether the server is lagging before retrying.
				startLagCheck(mc, now);
			} else {
				// Listed directly without a prompt.
				setPhase(Phase.RESTORE);
				phaseUntil = now + humanizer.between(300, 900);
			}
		}
	}

	/**
	 * Only screens that are about selling count as the confirm prompt; anything else that
	 * happens to open (resource pack prompts, server welcome dialogs, ...) is left alone.
	 */
	/** Remembers (across restarts) whether Donut asks for a confirm screen, and says when it changes. */
	private static void setNoConfirm(boolean on) {
		AutoDonutConfig cfg = AutoDonutConfig.get();
		if (cfg.donutNoConfirm == on) return;
		cfg.donutNoConfirm = on;
		AutoDonutConfig.save();
		com.autodonut.AutoDonut.LOGGER.info("[AutoDonut] Donut Auction Quick Sell {}", on ? "on: no confirm screen" : "off: confirm screen is back");
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null) notifyPlayer(player, on
				? "Donut's Auction Quick Sell is on: listing without the confirm screen."
				: "The confirm screen is back: confirming listings again.");
	}

	private static boolean looksLikeSellPrompt(Screen screen) {
		String title = screen.getTitle().getString().toLowerCase(Locale.ROOT);
		for (String w : new String[]{"sell", "sure", "confirm", "auction", "listing", "price"}) {
			if (title.contains(w)) return true;
		}
		if (screen instanceof AbstractContainerScreen<?> container) {
			return findConfirmSlot(container.getMenu()) >= 0;
		}
		List<Button> buttons = new ArrayList<>();
		collectButtons(screen.children(), buttons);
		boolean yes = false;
		boolean no = false;
		for (Button b : buttons) {
			String t = b.getMessage().getString().trim().toLowerCase(Locale.ROOT);
			if (t.equals("yes") || t.contains("confirm")) yes = true;
			if (t.equals("no") || t.contains("cancel")) no = true;
		}
		return yes && no;
	}

	private void tickConfirming(Minecraft mc, LocalPlayer player, long now) {
		if (now < phaseUntil) return;
		Screen open = view(mc);
		if (open == null || open != confirmScreen) {
			// The menu closed by itself.
			confirmScreen = null;
			setPhase(Phase.RESTORE);
			phaseUntil = now + humanizer.between(300, 900);
			return;
		}
		boolean confirmed = false;
		if (open instanceof AbstractContainerScreen<?> container) {
			// Chest-style confirm menu: click the confirm item.
			AbstractContainerMenu menu = container.getMenu();
			int slot = findConfirmSlot(menu);
			confirmed = slot >= 0 && InventoryActions.leftClick(mc, menu.containerId, slot);
		} else {
			// Dialog-style prompt ("Are you sure you want to sell this?" with No / Yes).
			Button button = findConfirmButton(open);
			if (button != null && stillMatches(sourceStack(player)) && putInHand(player)) {
				button.onPress(new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
				confirmed = true;
			}
		}
		if (confirmed) {
			status = "Confirmed";
			// A dialog is done once pressed; only a chest menu may still need closing later.
			if (!(phantom instanceof AbstractContainerScreen<?>)) phantom = null;
		} else {
			// Show the menu so the player can confirm by hand.
			if (phantom != null) handBack(mc);
			confirmScreen = null;
			notifyPlayer(player, "Couldn't find the confirm button, please confirm the listing yourself.");
		}
		if (confirmed && handMode != 0) {
			// Keep it held (server-side) until Donut reports the listing, then put everything back.
			setPhase(Phase.HOLDING);
			holdUntil = now + Math.round(CONFIRM_RETRY_MS * lagScale());
		} else {
			setPhase(Phase.RESTORE);
			phaseUntil = now + humanizer.between(700, 1400);
		}
	}

	/** Pings the server once to tell lag apart from a listing that simply didn't go through. */
	private void startLagCheck(Minecraft mc, long now) {
		if (!com.autodonut.client.ServerProbe.pingNow(mc)) {
			// Pings can't be checked on this version: just start over.
			retryFromStart(now);
			return;
		}
		lagCheckSentAt = now;
		setPhase(Phase.LAG_CHECK);
		phaseUntil = now + LAG_CHECK_MS;
		status = "Checking the server";
	}

	private void tickLagCheck(long now) {
		if (com.autodonut.client.ServerProbe.answeredSince(lagCheckSentAt)) {
			// The server answers quickly, so it isn't lag: try the listing again from the start.
			retryFromStart(now);
		} else if (now > phaseUntil) {
			// No answer: the server is lagging. Put things back and wait for the lag to clear.
			reset();
			lagFor(now, 10_000, "Server isn't answering (lag)");
			status = "Server not responding (Lag)";
		}
	}

	private void retryFromStart(long now) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null && !sentCommand.isEmpty()) {
			notifyPlayer(player, "/" + sentCommand + " got no confirm prompt. "
					+ (serverReply.isEmpty() ? "The server didn't reply." : "Server said: " + serverReply)
					+ (screensSeen.isEmpty() ? "" : " Menus seen: " + screensSeen));
		}
		reset();
		nextAllowedAt = now + humanizer.between(1000, 2500);
		status = "Didn't go through, trying again";
	}

	private void tickHolding(long now) {
		if (!serverConfirmed && now < holdUntil) return;
		Screen open = view(Minecraft.getInstance());
		if (!serverConfirmed && open != null && open == confirmScreen) {
			// The prompt is still there 3s after clicking: check for lag, then start over.
			startLagCheck(Minecraft.getInstance(), now);
			return;
		}
		restoreHand();
		setPhase(Phase.RESTORE);
		phaseUntil = now + humanizer.between(300, 700);
	}

	/**
	 * The confirm button in the auction menu: the last slot whose name mentions "confirm",
	 * otherwise the last lime/green item (the usual confirm colour). Player inventory slots
	 * are ignored.
	 */
	private static int findConfirmSlot(AbstractContainerMenu menu) {
		int byName = -1;
		int byColour = -1;
		for (int i = 0; i < menu.slots.size(); i++) {
			Slot slot = menu.slots.get(i);
			if (slot.container instanceof Inventory) continue;
			ItemStack stack = slot.getItem();
			if (stack.isEmpty()) continue;
			String name = stack.getHoverName().getString().toLowerCase(Locale.ROOT);
			String id = ItemIndex.idOf(stack.getItem());
			if (name.contains("confirm")) byName = i;
			else if (id.contains("lime") || id.contains("green")) byColour = i;
		}
		return byName >= 0 ? byName : byColour;
	}

	/**
	 * The confirming button of a dialog: the last enabled button labelled Yes / Confirm /
	 * Sell / Accept, otherwise the last enabled button that isn't No / Cancel / Back.
	 */
	static Button findConfirmButton(Screen screen) {
		List<Button> buttons = new ArrayList<>();
		collectButtons(screen.children(), buttons);
		Button labelled = null;
		Button fallback = null;
		for (Button b : buttons) {
			if (!b.active || !b.visible) continue;
			String t = b.getMessage().getString().trim().toLowerCase(Locale.ROOT);
			if (t.equals("no") || t.contains("cancel") || t.contains("back") || t.contains("close")) continue;
			fallback = b;
			if (t.contains("yes") || t.contains("confirm") || t.contains("sell") || t.contains("accept")) labelled = b;
		}
		return labelled != null ? labelled : fallback;
	}

	static void collectButtons(List<? extends GuiEventListener> children, List<Button> out) {
		for (GuiEventListener child : children) {
			if (child instanceof Button b) {
				if (!out.contains(b)) out.add(b);
				continue;
			}
			if (child instanceof ContainerEventHandler container) collectButtons(container.children(), out);
			if (child instanceof LayoutElement layout) {
				layout.visitWidgets(w -> {
					if (w instanceof Button b && !out.contains(b)) out.add(b);
				});
			}
		}
	}

	private void tickRestore(Minecraft mc, LocalPlayer player, AutoDonutConfig cfg, long now) {
		if (now < phaseUntil) return;
		// Give the server a few seconds to report the listing before judging it.
		if (!serverConfirmed && now - lastCommandAt < 4000 * lagScale()) return;
		// The item leaves through the confirm menu; closing it before that update arrives would leave a
		// ghost of the item in the slot (and Auto Auction would try to list it again), so give it a moment.
		if (serverConfirmed && phantom instanceof AbstractContainerScreen<?> && stillMatches(sourceStack(player))
				&& now - lastCommandAt < 1500 + 4000 * lagScale()) {
			return;
		}
		// Close a confirmation menu the server left open.
		if (phantom != null) {
			closePhantom(mc);
		} else if (confirmScreen != null && mc.gui.screen() == confirmScreen) {
			if (confirmScreen instanceof AbstractContainerScreen<?>) player.closeContainer();
			else confirmScreen.onClose();
		}
		confirmScreen = null;
		restoreHand();
		Inventory inv = player.getInventory();
		ItemStack held = inv.getItem(slot);

		// If the exact stack is still in hand, the server most likely refused the listing.
		boolean unchanged = !serverConfirmed && !held.isEmpty()
				&& ItemIndex.idOf(held.getItem()).equals(listedItemId) && held.getCount() == listedCount;
		if (unchanged) {
			notifyPlayer(player, "/" + sentCommand + " didn't list the item. "
					+ (serverReply.isEmpty() ? "The server didn't reply and no confirm menu opened." : "Server said: " + serverReply));
			// Only a real answer from the server counts: silence is lag (or the item being moved
			// back), and pausing the item for that left Auto Auction stuck until a rejoin.
			int count = serverReply.isEmpty() ? 0 : failures.merge(rule, 1, Integer::sum);
			if (count >= 2) {
				rulePausedUntil.put(rule, now + FAILURE_PAUSE_MS);
				failures.remove(rule);
				notifyPlayer(player, "Listing " + held.getHoverName().getString()
						+ " keeps failing, pausing that item for 3 minutes (the \"continue now\" key resumes it). Check the price and /ah.");
			}
		} else {
			failures.remove(rule);
			// Counted only once the item actually left: a refused or lost listing isn't a listing.
			recentListings.addLast(now);
			listedThisSession++;
			AuctionSlots.get().onListed();
			merges = 0;
			if (rule != null && rule != quickRule) {
				note(rule, "Listed", listedCount + " for $" + com.autodonut.client.config.PriceFormat.format(listedPrice), 3);
			}
		}

		boolean more = !unchanged && hasMoreToList(inv, cfg, now);
		if (!more) returnHome(player);
		if (more) {
			// More of the same job waiting: keep going at a quick, still irregular pace (no breaks mid-batch).
			// "Gap between items" (Safety): instant, or a pause that varies around the chosen time.
			int gap = cfg.itemGapTenths * 100;
			nextAllowedAt = gap == 0 ? now : now + humanizer.between(gap / 2, gap * 3 / 2);
		} else {
			nextAllowedAt = now + Math.round(humanizer.nextListingDelay(cfg.minDelaySeconds, cfg.maxDelaySeconds, cfg.randomBreaks)
					* cfg.listingDelayFactor());
		}
		reset();
	}

	/** Called for every system (non-player) message, including the action bar ({@code overlay}). */
	public void onGameMessage(Component message, boolean overlay) {
		long now = System.currentTimeMillis();
		String lower = message.getString().toLowerCase(Locale.ROOT);
		// Donut SMP shows a combat timer in the action bar and announces combat in chat.
		if (lower.contains("combat")) {
			if (lower.contains("no longer") || lower.contains("out of combat") || lower.contains("left combat")) {
				combatUntil = 0;
			} else {
				combatUntil = now + COMBAT_PAUSE_MS;
			}
			return;
		}
		if (overlay) {
			// Action-bar replies ("You must hold an item", ...) only explain a failure; they never count as one.
			if (lastCommandAt != 0 && now - lastCommandAt <= 6000 && serverReply.length() < 200) {
				serverReply += (serverReply.isEmpty() ? "" : " | ") + "[action bar] " + message.getString();
			}
			return;
		}
		AuctionSlots.get().onGameMessage(lower);
		if (lower.contains(" bought your ") || lower.contains("you collected your item")) {
			// A slot just freed up: look for something to list right away.
			nextAllowedAt = Math.min(nextAllowedAt, now + Math.round(humanizer.reaction(AutoDonutConfig.get().maxReactionSeconds) * AutoDonutConfig.get().speedFactor()));
		}
		if (lastCommandAt == 0 || now - lastCommandAt > 6000) return;
		// Remember what the server answered, to explain a listing that didn't go through.
		if (serverReply.length() < 200) serverReply += (serverReply.isEmpty() ? "" : " | ") + message.getString();
		for (String w : THROTTLE_WORDS) {
			if (lower.contains(w)) {
				lagFor(now, 10_000, "Commands are being blocked (server lag)");
				lagging = true;
				return;
			}
		}
		if (isListedMessage(lower)) {
			serverConfirmed = true;
			if (rule != null) failures.remove(rule);
			splitRetries = 0;
			return;
		}
		LocalPlayer player = Minecraft.getInstance().player;
		boolean quick = quickRule != null;
		if (isSlotLimit(lower)) {
			lastCommandAt = 0;
			if (rule != null) failures.remove(rule);
			splitRetries = 0;
			if (quick) {
				// Quick Sell only reports it; Auto Auction keeps running.
				if (player != null) notifyPlayer(player, "Can't auction: there are no free auction slots.");
			} else {
				if (player != null) notifyPlayer(player, "All auction slots are in use, Auto Auction waits until one of your items sells.");
			}
			reset();
			return;
		}
		for (String word : REFUSAL_WORDS) {
			if (lower.contains(word)) {
				lastCommandAt = 0;
				if (quick) {
					if (player != null) notifyPlayer(player, "The server refused the Quick Sell.");
					reset();
					return;
				}
				pausedUntil = now + SERVER_REFUSAL_PAUSE_MS;
				if (player != null) notifyPlayer(player, "The server refused a listing, pausing Auto Auction for 5 minutes.");
				return;
			}
		}
	}

	private static boolean isListedMessage(String lower) {
		if (lower.contains("not ") || lower.contains("n't") || lower.contains("cannot") || lower.contains("unable")) return false;
		for (String w : LISTED_WORDS) {
			if (lower.contains(w)) return true;
		}
		return false;
	}

	private static boolean isSlotLimit(String lower) {
		boolean aboutListings = lower.contains("listing") || lower.contains("listed") || lower.contains("auction") || lower.contains("slot");
		if (!aboutListings) return false;
		for (String w : SLOT_LIMIT_WORDS) {
			if (lower.contains(w)) return true;
		}
		return false;
	}

	private boolean stillMatches(ItemStack stack) {
		return rule != null && !stack.isEmpty() && (rule == quickRule || AutoDonutConfig.get().rules.contains(rule))
				&& rule.matches(ItemIndex.idOf(stack.getItem()), ItemIndex.tagsOf(stack), stack.getCount());
	}

	/**
	 * A server menu can stay open client-side with no screen showing it (a confirm menu the server
	 * never closed, a phantom left over). Inventory swaps then go nowhere, so every listing from the
	 * main inventory failed until the player rejoined. Close such a leftover; keep a real one.
	 */
	/** A free hotbar slot if there is one, otherwise the one after the selected slot. */
	/** An inventory item is brought into the active (selected) hotbar slot. */
	private static int hotbarTarget(Inventory inv) {
		return inv.getSelectedSlot();
	}

	private boolean movedIntoHotbar(LocalPlayer player) {
		ItemStack s = player.getInventory().getItem(slot);
		return player.containerMenu.getCarried().isEmpty() && !s.isEmpty() && stillMatches(s);
	}

	/** The server put the item back: try the move again a few times, then stop. */
	private void moveUndone(LocalPlayer player, long now) {
		com.autodonut.AutoDonut.LOGGER.warn("Server inventory: hotbar slot {} holds {}, inventory slot {} holds {}",
				slot, player.getInventory().getItem(slot), moveFrom, player.getInventory().getItem(moveFrom));
		ItemStack back = player.getInventory().getItem(moveFrom);
		if (!back.isEmpty() && stillMatches(back) && swapRetries++ < 3) {
			slot = moveFrom;
			moveFrom = -1;
			phaseUntil = now + Math.round(humanizer.between(600, 1200) * AutoDonutConfig.get().speedFactor());
			status = "The server moved the item back, trying again";
			return;
		}
		fail("The server kept moving the item back (lag), so nothing was listed");
	}

	/** The server put the item back (or never took it): retry the swap a few times, then stop. */
	private void movedBack(LocalPlayer player, long now) {
		com.autodonut.AutoDonut.LOGGER.warn("Server inventory: hand slot {} holds {}, item slot {} holds {}",
				heldSlot, player.getInventory().getItem(heldSlot), slot, player.getInventory().getItem(slot));
		ItemStack back = player.getInventory().getItem(slot);
		handMode = 0;
		if (!back.isEmpty() && stillMatches(back) && swapRetries++ < 3) {
			phaseUntil = now + Math.round(humanizer.between(600, 1200) * AutoDonutConfig.get().speedFactor());
			status = "The server moved the item back, trying again";
			return;
		}
		fail("The server kept moving the item back (lag), so nothing was listed");
	}

	/** Called when the server sends the player's whole inventory (window 0). */
	public void onInventorySynced() {
		syncedAt = System.currentTimeMillis();
	}

	/** The item is in the selected hotbar slot, the server holds that slot, and nothing is on the cursor. */
	private boolean inHandVerified(LocalPlayer player) {
		Inventory inv = player.getInventory();
		if (inv.getSelectedSlot() != heldSlot) {
			// The selection changed (a scroll got through): hold the swapped slot again for the
			// listing and give the player their choice back once the item is swapped back.
			playerPick = inv.getSelectedSlot();
			selectSlot(player, heldSlot);
		}
		if (!player.containerMenu.getCarried().isEmpty()) return false;
		ItemStack hand = inv.getItem(heldSlot);
		return !hand.isEmpty() && stillMatches(hand);
	}

	private boolean clearStaleMenu(LocalPlayer player) {
		if (player.containerMenu == player.inventoryMenu) return true;
		if (Minecraft.getInstance().gui.screen() != null) return false;
		phantom = null;
		player.closeContainer();
		return player.containerMenu == player.inventoryMenu;
	}

	private void fail(String reason) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null) notifyPlayer(player, reason);
		reset();
	}

	public static void notifyPlayer(LocalPlayer player, String message) {
		if (Compat.streamerMode()) return;
		player.sendSystemMessage(prefix().append(Component.literal(message).withStyle(ChatFormatting.YELLOW)));
	}

	private static net.minecraft.network.chat.MutableComponent prefix() {
		return Component.literal("[AutoDonut] ").withStyle(ChatFormatting.LIGHT_PURPLE);
	}

	private static String seconds(long ms) {
		long s = Math.max(0, (ms + 999) / 1000);
		return s >= 60 ? (s / 60) + "m " + (s % 60) + "s" : s + "s";
	}
}
