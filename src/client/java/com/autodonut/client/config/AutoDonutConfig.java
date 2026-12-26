package com.autodonut.client.config;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.fabricmc.loader.api.FabricLoader;

import com.autodonut.AutoDonut;

/** All user settings, stored as JSON in {@code config/autodonut.json}. */
public class AutoDonutConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static AutoDonutConfig instance;

	// Appearance
	public boolean darkMode = true;
	public String darkStyle = "Midnight";
	public String lightStyle = "Daylight";
	public String accent = "Donut Pink";

	// Auto Auction
	public boolean autoAuctionEnabled = false;
	public List<AuctionRule> rules = new ArrayList<>();
	/** Join part stacks of an item until they reach the amount to sell. */
	public boolean mergeStacks = true;
	/** Collect expired listings of Auto Auction items from Your Items, so they get listed again. */
	public boolean relistExpired = true;
	/** How often an item is relisted without selling before it's left in Your Items. */
	public int relistLimit = 3;
	/** Command sent to list the held item, without the leading slash. {price} is replaced with the total price. */
	public String sellCommand = "ah sell {price}";

	// Auto Buy
	public boolean autoBuyEnabled = false;
	public List<BuyRule> buyRules = new ArrayList<>();

	// Flows
	public List<com.autodonut.client.flow.Flow> flows = new ArrayList<>();

	// Safety
	public boolean onlyOnDonut = true;
	public int minDelaySeconds = 2;
	public int maxDelaySeconds = 6;
	/** Pause between items of one batch, in tenths of a second; 0 = instant. */
	public int itemGapTenths = 12;
	public int maxReactionSeconds = 2;
	public int maxListingsPerHour = 20;
	public boolean randomBreaks = true;
	public boolean pauseInMenus = true;
	/**
	 * While moving: false = "Micro-pause" (movement stops for the half second a listing takes),
	 * true = "Wait until still" (listings only start while standing still).
	 */
	public boolean auctionWaitStill = false;
	public boolean showHud = true;
	public boolean autoConfirm = true;
	public boolean confirmInBackground = true;
	/** Detected, not set by hand: Donut's "Auction Quick Sell" is on, so listings get no confirm screen. */
	public boolean donutNoConfirm = false;
	/** Answer hidden confirm prompts right away (keeps the moment inputs are blocked tiny). */
	public boolean instantBackgroundConfirm = true;
	/** Freeze Auto Auction while the AutoDonut panel is open. */
	public boolean pauseInPanel = true;
	/** The "continue now" key (default Y) skips the remaining wait before the next listing. */
	public boolean skipKeyEnabled = true;
	/** Ping the server every 10s (every 4s while it isn't answering) and pause when it doesn't respond. */
	public boolean serverCheck = true;
	public boolean streamerMode = false;
	/** Updating: look for new releases on start, and install them without asking. */
	public boolean checkUpdates = true;
	public boolean autoUpdate = false;
	/** Also offer beta builds: the newest code on main, before it is released. */
	public boolean betaUpdates = false;
	/** Quick Sell: pressing R opens Donut's own sell screen for the held item. */
	public boolean quickSellEnabled = true;
	/** Safety lockdown: everything stays off until the player boots AutoDonut up again. */
	public boolean lockdown = false;
	public String lockdownReason = "";
	/** Command sent by Quick Sell, without the slash. Donut then asks for the price itself. */
	public String quickSellCommand = "ah sell";
	/** 0 = Relaxed, 1 = Normal, 2 = Fast. Scales how quickly items are noticed and handled. */
	public int detectionSpeed = 1;
	/** Extra horizontal offset for the status label, added to the automatic position. */
	public int hudOffset = 0;
	/** Look-at HUD (Jade-style, fused with the status label). null = auto: on when Jade is installed. */
	public Boolean lookHud = null;
	/** HUD card background transparency in percent (0 = normal). */
	public int hudTransparency = 0;
	/** Look-at card style, a LookHud.Style name. */
	public String hudCardStyle = "AUTODONUT";
	/** What the look-at HUD shows. */
	public boolean hudHarvest = true;
	public boolean hudBlockDetails = true;
	public boolean hudMining = true;
	public boolean hudHealth = true;
	public boolean hudArmor = true;
	public boolean hudItemCount = true;
	public boolean hudStatusRow = true;
	/** Items outside the hotbar: 0 = move them to a free hotbar slot first, 1 = ignore them (hotbar only). */
	public int inventoryItems = 0;

	/** Multiplier for the wait between listings (Fast lists noticeably sooner). */
	public float listingDelayFactor() {
		return switch (detectionSpeed) {
			case 0 -> 1.3f;
			case 2 -> 0.4f;
			default -> 1f;
		};
	}

	/** Multiplier for reaction and handling delays. */
	public float speedFactor() {
		return switch (detectionSpeed) {
			case 0 -> 1.6f;
			case 2 -> 0.35f;
			default -> 1f;
		};
	}

	public static AutoDonutConfig get() {
		if (instance == null) load();
		return instance;
	}

	private static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve("autodonut.json");
	}

	/** Puts every Safety setting back to its default value. */
	public void resetSafety() {
		AutoDonutConfig d = new AutoDonutConfig();
		minDelaySeconds = d.minDelaySeconds;
		maxDelaySeconds = d.maxDelaySeconds;
		itemGapTenths = d.itemGapTenths;
		maxReactionSeconds = d.maxReactionSeconds;
		maxListingsPerHour = d.maxListingsPerHour;
		randomBreaks = d.randomBreaks;
		pauseInMenus = d.pauseInMenus;
		auctionWaitStill = d.auctionWaitStill;
		showHud = d.showHud;
		autoConfirm = d.autoConfirm;
		confirmInBackground = d.confirmInBackground;
		instantBackgroundConfirm = d.instantBackgroundConfirm;
		pauseInPanel = d.pauseInPanel;
		skipKeyEnabled = d.skipKeyEnabled;
		serverCheck = d.serverCheck;
		detectionSpeed = d.detectionSpeed;
		inventoryItems = d.inventoryItems;
	}

	/** Whether at least one item is fully set up (item + price). */
	public boolean hasAuctionItems() {
		return rules.stream().anyMatch(AuctionRule::isComplete);
	}

	/** Master switch: turning Auto Auction on or off does the same to every item. */
	public void setAutoAuction(boolean on) {
		autoAuctionEnabled = on;
		for (AuctionRule r : rules) r.enabled = on;
	}

	/**
	 * Keeps the master switch in step with the items: enabling an item turns Auto Auction on
	 * (other items stay as they are); disabling the last enabled item turns it off.
	 */
	public void onRuleToggled(AuctionRule rule) {
		if (rule.enabled) {
			autoAuctionEnabled = true;
		} else if (rules.stream().noneMatch(r -> r.enabled)) {
			autoAuctionEnabled = false;
		}
	}

	/** Removes an Auto Auction item; Auto Auction turns off when no enabled item is left. */
	public void removeRule(AuctionRule rule) {
		rules.remove(rule);
		if (rules.stream().noneMatch(r -> r.enabled && r.hasItems())) autoAuctionEnabled = false;
	}

	/** Whether at least one Auto Buy item is fully set up (item + budget). */
	public boolean hasBuyItems() {
		return buyRules.stream().anyMatch(BuyRule::isComplete);
	}

	/** Master switch for Auto Buy: turns every buy item on or off with it. */
	public void setAutoBuy(boolean on) {
		autoBuyEnabled = on;
		for (BuyRule r : buyRules) r.enabled = on;
	}

	/** Same as {@link #onRuleToggled} for Auto Buy items. */
	public void onBuyRuleToggled(BuyRule rule) {
		if (rule.enabled) {
			autoBuyEnabled = true;
		} else if (buyRules.stream().noneMatch(r -> r.enabled)) {
			autoBuyEnabled = false;
		}
	}

	/** After adding or deleting a buy item: Auto Buy is on exactly when at least one item is. */
	public void syncAutoBuy() {
		autoBuyEnabled = buyRules.stream().anyMatch(r -> r.enabled);
	}

	/** Problem from the last load, or null if the file was fine. */
	public static String lastLoadProblem;

	public static void load() {
		lastLoadProblem = null;
		Path path = path();
		if (Files.exists(path)) {
			try (Reader reader = Files.newBufferedReader(path)) {
				instance = GSON.fromJson(reader, AutoDonutConfig.class);
			} catch (IOException | RuntimeException e) {
				AutoDonut.LOGGER.error("Failed to read {}, using defaults", path, e);
				lastLoadProblem = "autodonut.json couldn't be read (" + e.getClass().getSimpleName() + "). Defaults are being used.";
			}
		}
		if (instance == null) instance = new AutoDonutConfig();
		instance.sanitize();
	}

	/**
	 * Checks that the settings file can be read, without replacing the settings in use.
	 * Returns a problem description, or null when the file is fine (or doesn't exist yet).
	 */
	public static String check() {
		Path path = path();
		if (!Files.exists(path)) return null;
		try (Reader reader = Files.newBufferedReader(path)) {
			GSON.fromJson(reader, AutoDonutConfig.class);
			return null;
		} catch (IOException | RuntimeException e) {
			return "autodonut.json couldn't be read (" + e.getClass().getSimpleName() + "). Defaults are being used.";
		}
	}

	public static void save() {
		if (instance == null) return;
		Path path = path();
		try {
			Files.createDirectories(path.getParent());
			try (Writer writer = Files.newBufferedWriter(path)) {
				GSON.toJson(instance, writer);
			}
		} catch (IOException e) {
			AutoDonut.LOGGER.error("Failed to save {}", path, e);
		}
	}

	private void sanitize() {
		if (rules == null) rules = new ArrayList<>();
		rules.removeIf(r -> r == null);
		for (AuctionRule r : rules) r.sanitize();
		if (buyRules == null) buyRules = new ArrayList<>();
		buyRules.removeIf(r -> r == null);
		for (BuyRule r : buyRules) r.sanitize();
		if (flows == null) flows = new ArrayList<>();
		flows.removeIf(f -> f == null);
		for (var f : flows) f.sanitize();
		if (darkStyle == null) darkStyle = "Midnight";
		if (lightStyle == null) lightStyle = "Daylight";
		if (accent == null) accent = "Donut Pink";
		if (sellCommand == null || sellCommand.isBlank()) sellCommand = "ah sell {price}";
		if (quickSellCommand == null || quickSellCommand.isBlank()) quickSellCommand = "ah sell";
		minDelaySeconds = Math.clamp(minDelaySeconds, 1, 120);
		maxDelaySeconds = Math.clamp(maxDelaySeconds, minDelaySeconds, 300);
		itemGapTenths = Math.clamp(itemGapTenths, 0, 50);
		relistLimit = Math.clamp(relistLimit, 1, 10);
		maxReactionSeconds = Math.clamp(maxReactionSeconds, 1, 15);
		maxListingsPerHour = Math.clamp(maxListingsPerHour, 1, 60);
		detectionSpeed = Math.clamp(detectionSpeed, 0, 2);
		// AutoDonut only ever runs on Donut SMP.
		onlyOnDonut = true;
		hudOffset = Math.clamp(hudOffset, -60, 200);
		if (hudCardStyle == null) hudCardStyle = "AUTODONUT";
		hudTransparency = Math.clamp(hudTransparency, 0, 80);
	}
}
