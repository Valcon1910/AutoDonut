package com.autodonut.test;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.world.phys.Vec3;

import com.autodonut.client.auction.AutoAuctionController;
import com.autodonut.client.auction.AutoBuyController;
import com.autodonut.client.config.BuyRule;
import com.autodonut.client.config.AuctionRule;
import com.autodonut.client.config.AutoDonutConfig;
import com.autodonut.client.config.QuantityMode;

/**
 * Walks forward the whole time while Auto Auction lists a diamond from a hotbar slot that isn't
 * selected, and scrolls the hotbar in the middle of the listing. Passes when:
 * - the diamond (not the selected sword, not the slot scrolled to) is what got sold,
 * - no screen ever opened (the confirm menu stayed a phantom),
 * - the forward key stayed held and the player kept moving through the whole listing,
 * - the scrolled-to slot reached the server right after the listing.
 */
public final class AutoAuctionClientTest implements FabricClientGameTest {
	private boolean screenOpened;
	private boolean scrolled;
	private boolean sawGuard;
	private int ticksForwardReleased;
	private Vec3 posAtGuard;
	private Vec3 posAtEnd;
	/** Fastest horizontal speed seen while the item was in hand / the menu was open. */
	private double maxSpeedInFlight;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		try (TestSingleplayerContext world = ctx.worldBuilder().create()) {
			world.getConnection().waitForChunksRender();
			var server = world.getServer();
			server.runCommand("gamemode survival @a");
			if (System.getenv("AUTODONUT_SHOTS") != null) {
				storeShots(ctx, server);
				return;
			}
			server.runCommand("clear @a");
			server.runCommand("item replace entity @a hotbar.0 with stone_sword");
			server.runCommand("item replace entity @a hotbar.2 with cobblestone 5");
			server.runCommand("item replace entity @a hotbar.3 with dirt 7");
			server.runCommand("fill ~-3 ~ ~-3 ~3 ~3 ~250 air");
			ctx.runOnClient(mc -> mc.player.getInventory().setSelectedSlot(0));
			ctx.waitTicks(5);
			ctx.runOnClient(mc -> {
				AutoDonutConfig cfg = AutoDonutConfig.get();
				cfg.onlyOnDonut = false;
				cfg.serverCheck = false;
				cfg.autoConfirm = true;
				cfg.confirmInBackground = true;
				cfg.minDelaySeconds = 1;
				cfg.maxDelaySeconds = 2;
				cfg.rules.clear();
				AuctionRule r = new AuctionRule();
				r.items.add("minecraft:diamond");
				r.priceText = "1500";
				r.pricePerItem = false;
				r.mode = QuantityMode.EXACTLY;
				r.amount = 1;
				r.enabled = true;
				cfg.rules.add(r);
				cfg.autoAuctionEnabled = true;
				AutoAuctionController.get().onJoin();
			});

			// Chest-style confirm menu: diamond in slot 4, sword selected, scroll to the cobblestone mid-listing.
			listWhileWalking(ctx, world, "chest menu", "hotbar.4", 2);
			// Dialog-style "Are you sure you want to sell this?" No / Yes: scroll to the dirt mid-listing.
			MockDonutServer.useDialog = true;
			listWhileWalking(ctx, world, "dialog", "hotbar.6", 3);
			// Chest menu the server leaves open: the item must really be gone on the client afterwards.
			MockDonutServer.useDialog = false;
			MockDonutServer.keepMenuOpen = true;
			listWhileWalking(ctx, world, "chest left open (main inventory)", "inventory.10", 4);
			MockDonutServer.keepMenuOpen = false;
			ctx.waitTicks(40);
			int ghost = ctx.computeOnClient(mc -> mc.player.getInventory().countItem(net.minecraft.world.item.Items.DIAMOND));
			int sells = MockDonutServer.sellCommands;
			System.out.println("[AutoDonutTest] after left-open chest: client diamonds=" + ghost + " sellCommands=" + sells);
			check(ghost == 0, "a ghost diamond stayed in the inventory");
			check(sells == 3, "Auto Auction tried to list a ghost item: sellCommands=" + sells);

			// "Wait until still": nothing is listed while walking; it lists once the player stops.
			ctx.runOnClient(mc -> AutoDonutConfig.get().auctionWaitStill = true);
			MockDonutServer.lastSoldItem = null;
			server.runCommand("item replace entity @a hotbar.5 with diamond 1");
			ctx.runOnClient(mc -> AutoAuctionController.get().skipWait());
			ctx.getInput().holdKey(o -> o.keyUp);
			ctx.waitTicks(80);
			int whileWalking = MockDonutServer.sellCommands;
			ctx.getInput().releaseKey(o -> o.keyUp);
			ctx.waitFor(mc -> MockDonutServer.lastSoldItem != null, 20 * 20);
			System.out.println("[AutoDonutTest] wait-until-still: sellsWhileWalking=" + (whileWalking - sells) + " soldAfterStopping=" + MockDonutServer.lastSoldItem);
			check(whileWalking == sells, "listed while walking in wait-until-still mode");
			ctx.runOnClient(mc -> AutoDonutConfig.get().auctionWaitStill = false);
			ctx.waitTicks(20);

			// Auto Buy: cheapest diamond within budget, confirmed off screen (chest menu, then dialog).
			ctx.runOnClient(mc -> {
				AutoDonutConfig cfg = AutoDonutConfig.get();
				cfg.autoAuctionEnabled = false;
				cfg.minDelaySeconds = 1;
				cfg.maxDelaySeconds = 2;
				cfg.buyRules.clear();
				BuyRule b = new BuyRule();
				b.items.add("minecraft:diamond");
				b.budgetMode = BuyRule.BudgetMode.MAX;
				b.budgetMax = 1000;
				b.searchMode = BuyRule.SearchMode.SEARCH;
				b.speed = BuyRule.Speed.FAST;
				b.enabled = true;
				cfg.buyRules.add(b);
				cfg.autoBuyEnabled = true;
			});
			MockDonutServer.useDialog = false;
			buyStandingStill(ctx, "chest menu");
			MockDonutServer.useDialog = true;
			buyStandingStill(ctx, "dialog");
			ctx.runOnClient(mc -> AutoDonutConfig.get().autoBuyEnabled = false);
			ctx.runOnClient(mc -> mc.getDebugOverlay().toggleProfilerChart());
			ctx.waitTicks(60);
			ctx.takeScreenshot("profiler-donut");
			ctx.runOnClient(mc -> mc.getDebugOverlay().toggleProfilerChart());
			System.out.println("[AutoDonutTest] PASSED");
		}
	}

	private void buyStandingStill(ClientGameTestContext ctx, String kind) {
		screenOpened = false;
		MockDonutServer.lastBoughtItem = null;
		MockDonutServer.lastBoughtPrice = 0;
		int before = ctx.computeOnClient(mc -> mc.player.getInventory().countItem(net.minecraft.world.item.Items.DIAMOND));
		ctx.waitFor(mc -> {
			if (mc.gui.screen() != null) screenOpened = true;
			return MockDonutServer.lastBoughtItem != null && !AutoBuyController.get().busy();
		}, 20 * 40);
		ctx.waitTicks(10);
		int after = ctx.computeOnClient(mc -> mc.player.getInventory().countItem(net.minecraft.world.item.Items.DIAMOND));
		boolean menuLeftOpen = ctx.computeOnClient(mc -> mc.player.containerMenu != mc.player.inventoryMenu);
		String status = ctx.computeOnClient(mc -> AutoBuyController.get().status());
		String inv = ctx.computeOnClient(mc -> {
			StringBuilder sb = new StringBuilder();
			var in = mc.player.getInventory();
			for (int i = 0; i < 36; i++) if (!in.getItem(i).isEmpty()) sb.append(i).append('=').append(in.getItem(i).getItem()).append('x').append(in.getItem(i).getCount()).append(' ');
			return sb.toString();
		});
		System.out.println("[AutoDonutTest] inventory: " + inv + " carried=" + ctx.computeOnClient(mc -> mc.player.containerMenu.getCarried()));
		String report = "buy " + kind + ": bought=" + MockDonutServer.lastBoughtItem + " price=" + MockDonutServer.lastBoughtPrice
				+ " screenOpened=" + screenOpened + " diamonds " + before + "->" + after + " menuLeftOpen=" + menuLeftOpen
				+ " bought(session)=" + ctx.computeOnClient(mc -> AutoBuyController.get().boughtThisSession()) + " status=" + status;
		System.out.println("[AutoDonutTest] " + report);
		check("diamond".equals(shortId(MockDonutServer.lastBoughtItem)) && MockDonutServer.lastBoughtPrice == 900, "bought the wrong listing: " + report);
		check(!screenOpened, "a screen opened while buying: " + report);
		check(after == before + 1, "the diamond never arrived: " + report);
		check(!menuLeftOpen, "a menu was left open: " + report);
	}

	private void listWhileWalking(ClientGameTestContext ctx, TestSingleplayerContext world, String kind, String diamondSlot, int scrollTo) {
		var server = world.getServer();
		screenOpened = false;
		scrolled = false;
		sawGuard = false;
		ticksForwardReleased = 0;
		posAtGuard = null;
		posAtEnd = null;
		maxSpeedInFlight = 0;
		MockDonutServer.lastSoldItem = null;
		MockDonutServer.lastSoldPrice = 0;
		server.runCommand("clear @a diamond");
		server.runCommand("item replace entity @a " + diamondSlot + " with diamond 1");
		ctx.waitTicks(3);
		ctx.runOnClient(mc -> AutoAuctionController.get().skipWait());

		ctx.getInput().holdKey(o -> o.keyUp);
		ctx.waitFor(mc -> {
			AutoAuctionController a = AutoAuctionController.get();
			if (mc.gui.screen() != null) screenOpened = true;
			if (!mc.options.keyUp.isDown()) ticksForwardReleased++;
			if (a.guardingInput()) {
				var v = mc.player.getDeltaMovement();
				maxSpeedInFlight = Math.max(maxSpeedInFlight, Math.sqrt(v.x * v.x + v.z * v.z));
				if (!sawGuard) posAtGuard = mc.player.position();
				sawGuard = true;
				if (!scrolled) {
					// Same effect as the mouse wheel: the client changes its selected slot.
					mc.player.getInventory().setSelectedSlot(scrollTo);
					scrolled = true;
				}
			}
			if (MockDonutServer.lastSoldItem != null && !a.guardingInput()) {
				posAtEnd = mc.player.position();
				return true;
			}
			return false;
		}, 20 * 40);
		ctx.waitTicks(20);
		Vec3 resumed = ctx.computeOnClient(mc -> mc.player.position());
		ctx.waitTicks(20);
		double walkedAfter = resumed.distanceTo(ctx.computeOnClient(mc -> mc.player.position()));
		int serverSlot = server.computeOnServer(s -> world.getConnection().getServerPlayer().getInventory().getSelectedSlot());
		String status = ctx.computeOnClient(mc -> AutoAuctionController.get().status());
		ctx.takeScreenshot("auto-auction-walking-" + kind.replace(' ', '-'));
		ctx.getInput().releaseKey(o -> o.keyUp);
		ctx.waitTicks(5);

		double walked = posAtGuard == null || posAtEnd == null ? 0 : posAtGuard.distanceTo(posAtEnd);
		boolean swordBack = ctx.computeOnClient(mc -> mc.player.getInventory().getItem(0).getItem() == net.minecraft.world.item.Items.STONE_SWORD);
		String report = kind + ": sold=" + MockDonutServer.lastSoldItem + " price=" + MockDonutServer.lastSoldPrice
				+ " screenOpened=" + screenOpened + " forwardReleasedTicks=" + ticksForwardReleased
				+ " walkedDuringListing=" + String.format("%.2f", walked) + " maxSpeedInFlight=" + String.format("%.3f", maxSpeedInFlight)
				+ " walkedAfter(1s)=" + String.format("%.2f", walkedAfter) + " swordBack=" + swordBack + " serverSlotAfter=" + serverSlot + " status=" + status;
		System.out.println("[AutoDonutTest] " + report);
		check("diamond".equals(shortId(MockDonutServer.lastSoldItem)), "sold the wrong item: " + report);
		check(MockDonutServer.lastSoldPrice == 1500, "wrong price: " + report);
		check(!screenOpened, "a screen opened mid-listing: " + report);
		check(ticksForwardReleased == 0, "the forward key was released: " + report);
		check(sawGuard && maxSpeedInFlight < 0.02, "the player moved while the menu was open: " + report);
		check(walkedAfter > 2, "walking didn't resume after the listing: " + report);
		check(swordBack, "the player's own item wasn't swapped back: " + report);
		check(serverSlot == scrollTo, "the scrolled slot never reached the server: " + report);
	}

	private static String shortId(String id) {
		return id == null ? "null" : id.substring(id.indexOf(':') + 1);
	}

	private static void check(boolean ok, String message) {
		if (!ok) throw new AssertionError(message);
	}

	/** Screenshots of each panel page for the CurseForge page (only with AUTODONUT_SHOTS set). */
	private void storeShots(ClientGameTestContext ctx, net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext server) {
		ctx.getInput().resizeWindow(1920, 1080);
		ctx.waitTicks(5);
		ctx.runOnClient(mc -> {
			try {
				var f = com.autodonut.client.ServerContext.class.getDeclaredField("host");
				f.setAccessible(true);
				f.set(null, "donutsmp.net");
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
			mc.options.guiScale().set(3);
			mc.resizeGui();
			AutoDonutConfig cfg = AutoDonutConfig.get();
			cfg.rules.clear();
			String[][] sells = { { "minecraft:diamond", "1.5k" }, { "minecraft:netherite_ingot", "45k" }, { "minecraft:elytra", "2m" },
					{ "minecraft:totem_of_undying", "18k" }, { "minecraft:shulker_box", "35k" }, { "minecraft:golden_apple", "900" } };
			for (String[] it : sells) {
				AuctionRule r = new AuctionRule();
				r.items.add(it[0]);
				r.priceText = it[1];
				r.mode = QuantityMode.EXACTLY;
				r.amount = 1;
				r.enabled = true;
				cfg.rules.add(r);
			}
			cfg.buyRules.clear();
			Object[][] buys = { { "minecraft:diamond", 900L }, { "minecraft:enchanted_golden_apple", 25000L }, { "minecraft:beacon", 120000L }, { "minecraft:spawner", 900000L } };
			for (Object[] it : buys) {
				BuyRule b = new BuyRule();
				b.items.add((String) it[0]);
				b.budgetMode = BuyRule.BudgetMode.MAX;
				b.budgetMax = (Long) it[1];
				b.enabled = true;
				cfg.buyRules.add(b);
			}
			cfg.donutNoConfirm = true;
			cfg.onlyOnDonut = true;
			cfg.serverCheck = false;
			cfg.autoAuctionEnabled = true;
			cfg.autoBuyEnabled = true;
		});
		String[] pages = { "HOME", "AUCTION", "AUTOBUY", "SAFETY", "HUD", "UI_STYLE" };
		for (String name : pages) {
			ctx.setScreen(() -> new com.autodonut.client.ui.AutoDonutScreen());
			ctx.waitTicks(10);
			ctx.runOnClient(mc -> {
				try {
					Object screen = mc.gui.screen();
					Class<?> c = screen.getClass();
					Class<?> pageType = Class.forName(c.getName() + "$Page");
					Object page = null;
					for (Object o : pageType.getEnumConstants()) if (((Enum<?>) o).name().equals(name)) page = o;
					var m = c.getDeclaredMethod("setPage", pageType);
					m.setAccessible(true);
					m.invoke(screen, page);
				} catch (ReflectiveOperationException e) {
					throw new RuntimeException(e);
				}
			});
			ctx.waitTicks(40);
			ctx.takeScreenshot(net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions.of("store-" + name.toLowerCase()));
		}
		ctx.setScreen(() -> null);
		// In game: the look-at HUD on a block and the status badge while Auto Auction works.
		server.runCommand("gamerule show_advancement_messages false");
		server.runCommand("gamerule announceAdvancements false");
		server.runCommand("advancement grant @a everything");
		server.runCommand("setblock ~ ~1 ~3 diamond_ore");
		server.runCommand("item replace entity @a hotbar.0 with diamond_pickaxe");
		server.runCommand("item replace entity @a hotbar.3 with diamond 1");
		server.runCommand("item replace entity @a inventory.4 with diamond 1");
		ctx.runOnClient(mc -> {
			try {
				var f = com.autodonut.client.ServerContext.class.getDeclaredField("host");
				f.setAccessible(true);
				f.set(null, null);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
			AutoDonutConfig.get().onlyOnDonut = false;
			AutoDonutConfig.get().minDelaySeconds = 1;
			AutoDonutConfig.get().maxDelaySeconds = 2;
			mc.player.getInventory().setSelectedSlot(0);
			mc.player.setXRot(10);
			mc.player.setYRot(0);
			AutoDonutConfig.get().autoBuyEnabled = false;
			AutoDonutConfig.get().autoAuctionEnabled = true;
		});
		server.runCommand("item replace entity @a hotbar.5 with diamond 1");
		for (int i = 0; i < 10; i++) {
			ctx.waitTicks(10);
			ctx.runOnClient(mc -> {
				mc.gui.toastManager().clear();
				for (var f : mc.gui.getClass().getDeclaredFields()) {
					if (f.getType() == net.minecraft.client.gui.components.ChatComponent.class) {
						try {
							f.setAccessible(true);
							((net.minecraft.client.gui.components.ChatComponent) f.get(mc.gui)).clearMessages(false);
						} catch (ReflectiveOperationException e) {
							throw new RuntimeException(e);
						}
					}
				}
			});
			ctx.waitTicks(2);
			ctx.takeScreenshot("store-ingame-" + i);
		}
		ctx.runOnClient(mc -> AutoDonutConfig.get().autoAuctionEnabled = false);
	}
}
