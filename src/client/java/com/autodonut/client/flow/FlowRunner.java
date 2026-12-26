package com.autodonut.client.flow;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.StackedItemContents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import com.autodonut.AutoDonut;
import com.autodonut.client.Lockdown;
import com.autodonut.client.ServerContext;
import com.autodonut.client.auction.AuctionSlots;
import com.autodonut.client.auction.AutoAuctionController;
import com.autodonut.client.auction.AutoBuyController;
import com.autodonut.client.auction.InventoryActions;
import com.autodonut.client.auction.ItemIndex;
import com.autodonut.client.auction.MarketWatch;
import com.autodonut.client.config.AutoDonutConfig;

/**
 * Runs flows, one at a time and one block at a time. It only uses chests and tables within normal
 * reach and in view, stands still while a menu is open, and checks with the server that every step
 * really happened before going on. Taking damage stops everything.
 */
public final class FlowRunner {
	private static final FlowRunner INSTANCE = new FlowRunner();
	private static final int MAX_TRIES = 3;
	private static final int MAX_FAILS = 3;
	private static final long STILL_MS = 600;

	/** How a flow is doing: 0 = neutral, 1 = working, 2 = needs attention, 3 = done. */
	public record Note(String text, int tone) { }

	private enum Phase { BEGIN, LOOK, OPENING, WORK, CRAFTED, SETTLE, CLOSED, GATHERED, SELLING }

	private final Map<String, Note> notes = new HashMap<>();
	private final Map<String, Long> nextAt = new HashMap<>();
	private final Map<String, Integer> fails = new HashMap<>();
	/** Clicks still to send in the open menu: slot, mouse button. */
	private final Deque<int[]> clicks = new ArrayDeque<>();

	private Flow flow;
	private FlowWalk walk;
	private Flow.Node node;
	private Phase phase = Phase.BEGIN;
	private long until, stepSince;
	private int tries;
	/** How many of the item the inventory should hold once this step is done; -1 = not worked out yet. */
	private int target = -1;
	private int lastCount, stuck, placed, madeBefore, soldBefore, listSlot;
	private boolean waiting;
	private Screen phantom;
	private long lastMovedAt, warmupUntil, lagSince;
	private float lastHealth = -1;
	private String status = "";
	/** Something worth saying once the run is over, instead of "Finished". */
	private String remark;

	private FlowRunner() {
	}

	public static FlowRunner get() {
		return INSTANCE;
	}

	/** True while a flow needs the hands or menus; the other features wait then. */
	public boolean busy() {
		return flow != null && !waiting;
	}

	public boolean pricing() {
		return flow != null && node != null && node.kind == BlockKind.MARKET;
	}

	/** Whether a flow is in the middle of a run (also while it's waiting). */
	public boolean running() {
		return flow != null;
	}

	public boolean isRunning(Flow f) {
		return flow != null && flow.id.equals(f.id);
	}

	public String status() {
		return flow == null ? "" : flow.name + ": " + status;
	}

	/** The block being worked on in this flow, or null. */
	public String activeNode(Flow f) {
		return isRunning(f) && node != null ? node.id : null;
	}

	public Set<Flow.Wire> litWires(Flow f) {
		return isRunning(f) ? walk.taken : Set.of();
	}

	public Note note(Flow f) {
		if (isRunning(f)) return new Note(status, 1);
		Note n = notes.get(f.id);
		if (f.enabled) {
			long left = nextAt.getOrDefault(f.id, 0L) - System.currentTimeMillis();
			if (left > 0) return new Note("Next run in " + time(left) + (n == null ? "" : ". Last: " + n.text), n == null ? 0 : n.tone);
			return new Note("Waiting to start", 0);
		}
		return n;
	}

	private static String time(long ms) {
		long s = (ms + 999) / 1000;
		return s < 90 ? s + "s" : (s + 59) / 60 + " min";
	}

	/** Turns a flow on or off. Returns why it can't start, or null. */
	public String setEnabled(Flow f, boolean on) {
		if (on) {
			String problem = f.problem();
			if (problem != null) return problem;
			nextAt.remove(f.id);
			fails.remove(f.id);
			notes.remove(f.id);
		} else if (isRunning(f)) {
			finish(new Note("Stopped", 0), false);
		}
		f.enabled = on;
		AutoDonutConfig.save();
		return null;
	}

	/** The editor changed a running flow: it can't go on with the old blocks. */
	public void edited(Flow f) {
		if (isRunning(f)) finish(new Note("Stopped, the flow was edited", 0), false);
		f.enabled = false;
	}

	public void forget(Flow f) {
		setEnabled(f, false);
		notes.remove(f.id);
	}

	/** The stop key: every flow off, at once. */
	public void stopAll() {
		boolean any = false;
		for (Flow f : AutoDonutConfig.get().flows) {
			any |= f.enabled;
			if (f.enabled) setEnabled(f, false);
		}
		LocalPlayer p = Minecraft.getInstance().player;
		if (any && p != null) AutoAuctionController.notifyPlayer(p, "All flows stopped.");
	}

	public void onJoin() {
		warmupUntil = System.currentTimeMillis() + 10_000;
		lastHealth = -1;
		// A flow without a schedule was a one-time request; it doesn't start by itself later.
		for (Flow f : AutoDonutConfig.get().flows) if (f.everyMinutes() <= 0) f.enabled = false;
	}

	public void onDisconnect() {
		if (flow != null) finish(new Note("Stopped, you left the server", 0), false);
		nextAt.clear();
	}

	// ---- menus ----

	/** Keeps the chests and tables a flow opens off screen (see GuiMixin). */
	public boolean onSetScreen(Screen screen) {
		if (screen == null || flow == null) return false;
		LocalPlayer player = Minecraft.getInstance().player;
		if (phase == Phase.OPENING && player != null && screen instanceof AbstractContainerScreen<?> c
				&& c.getMenu() == player.containerMenu && player.containerMenu != player.inventoryMenu) {
			phantom = screen;
			return true;
		}
		// The player opened something of their own: close ours first and redo the step afterwards.
		if (phantom != null || phase == Phase.OPENING) restart();
		return false;
	}

	private void closeMenu() {
		clicks.clear();
		Screen p = phantom;
		phantom = null;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player != null && p instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu
				&& player.containerMenu != player.inventoryMenu) {
			returnCursor(mc, player);
			player.closeContainer();
		}
	}

	/** Never close a menu with an item on the cursor: with a full inventory it would be dropped. */
	private static void returnCursor(Minecraft mc, LocalPlayer player) {
		AbstractContainerMenu menu = player.containerMenu;
		if (menu.getCarried().isEmpty()) return;
		for (int pass = 0; pass < 2; pass++) {
			for (int i = menu.slots.size() - 1; i >= 0; i--) {
				Slot s = menu.getSlot(i);
				ItemStack in = s.getItem();
				boolean fits = pass == 0 ? !in.isEmpty() && ItemStack.isSameItemSameComponents(in, menu.getCarried()) && in.getCount() < in.getMaxStackSize()
						: in.isEmpty() && s.mayPlace(menu.getCarried());
				if (!fits) continue;
				InventoryActions.leftClick(mc, menu.containerId, i);
				if (menu.getCarried().isEmpty()) return;
			}
		}
	}

	private void restart() {
		closeMenu();
		phase = Phase.BEGIN;
		until = System.currentTimeMillis() + 400;
	}

	// ---- running ----

	public void tick(Minecraft mc) {
		LocalPlayer player = mc.player;
		long now = System.currentTimeMillis();
		if (player == null || mc.level == null || mc.gameMode == null) {
			lastHealth = -1;
			return;
		}
		float health = player.getHealth() + player.getAbsorptionAmount();
		boolean hurt = lastHealth >= 0 && health < lastHealth - 0.01f && player.hurtTime > 0;
		lastHealth = health;
		if ((hurt || player.isDeadOrDying()) && flow != null) {
			AutoAuctionController.notifyPlayer(player, "Flow \"" + flow.name + "\" stopped: you took damage.");
			flow.enabled = false;
			finish(new Note("Stopped, you took damage", 2), false);
			AutoDonutConfig.save();
			return;
		}
		var v = player.getDeltaMovement();
		var o = mc.options;
		if (v.x * v.x + v.z * v.z > 0.003 || o.keyUp.isDown() || o.keyDown.isDown() || o.keyLeft.isDown()
				|| o.keyRight.isDown() || o.keyJump.isDown()) lastMovedAt = now;

		if (flow == null) {
			pickNext(mc, now);
			return;
		}
		String hold = hold(mc, player, now);
		if (hold != null) {
			// A half-done menu step is redone afterwards; what already moved is counted.
			if (phantom != null || phase == Phase.LOOK || phase == Phase.OPENING || !clicks.isEmpty()) {
				if (phantom == null) finishInventoryClicks(mc, player);
				restart();
			}
			status = hold;
			return;
		}
		if (now < until && phase != Phase.OPENING) return;
		try {
			step(mc, player, now);
		} catch (IllegalArgumentException e) {
			fail(e.getMessage());
		}
	}

	/** Own-inventory clicks have no menu to close: put a held item back before pausing. */
	private void finishInventoryClicks(Minecraft mc, LocalPlayer player) {
		clicks.clear();
		if (player.containerMenu == player.inventoryMenu) returnCursor(mc, player);
	}

	private void pickNext(Minecraft mc, long now) {
		AutoDonutConfig cfg = AutoDonutConfig.get();
		if (now < warmupUntil || Lockdown.active() || com.autodonut.client.ui.BootOverlay.booting() || mc.gui.screen() != null
				|| (cfg.onlyOnDonut && !ServerContext.isOnDonut())) return;
		Flow next = null;
		for (Flow f : cfg.flows) {
			long at = nextAt.getOrDefault(f.id, 0L);
			if (f.enabled && at <= now && (next == null || at < nextAt.getOrDefault(next.id, 0L))) next = f;
		}
		if (next == null) return;
		String problem = next.problem();
		if (problem != null) {
			next.enabled = false;
			notes.put(next.id, new Note(problem, 2));
			AutoDonutConfig.save();
			return;
		}
		flow = next;
		walk = new FlowWalk(flow);
		status = "Starting";
		remark = null;
		advance();
	}

	/** Why nothing may be done right now, or null. */
	private String hold(Minecraft mc, LocalPlayer player, long now) {
		AutoAuctionController auction = AutoAuctionController.get();
		waiting = false;
		if (Lockdown.active()) return "Offline (safety lockdown)";
		if (com.autodonut.client.ui.BootOverlay.booting()) return "Booting up";
		if (AutoDonutConfig.get().onlyOnDonut && !ServerContext.isOnDonut()) return "Waiting for Donut SMP";
		if (auction.inCombat()) return "Waiting until combat ends";
		// These two hand the menus to other parts of AutoDonut and look after themselves.
		if (phase == Phase.SELLING || node.kind == BlockKind.MARKET) {
			waiting = node.kind == BlockKind.LIST && auction.busy() && !auction.quickSelling();
			return null;
		}
		if (node.kind == BlockKind.WAIT && phase != Phase.BEGIN) return null;
		if (auction.lagging()) return "Waiting for the server (lag)";
		if (mc.gui.screen() != null) return "Waiting until you close the menu";
		if (now - lastMovedAt < STILL_MS) return "Stand still to go on";
		if (player.isShiftKeyDown()) return "Stop sneaking to go on";
		if (phantom == null && phase != Phase.OPENING) {
			if (auction.busy() || AuctionSlots.get().busy() || AutoBuyController.get().busy() || MarketWatch.get().busy()
					|| AuctionSlots.get().closingLateMenus()) {
				waiting = true;
				return "Waiting for its turn";
			}
			if (player.containerMenu != player.inventoryMenu) return "Waiting until you close the menu";
		}
		return null;
	}

	private void advance() {
		advance(0);
	}

	/** This block is done: on along one of its outputs. */
	private void advance(int port) {
		if (node != null) walk.leave(node, port);
		node = walk.next();
		phase = Phase.BEGIN;
		target = -1;
		tries = 0;
		until = System.currentTimeMillis() + 150;
		stepSince = System.currentTimeMillis();
		if (node == null) finish(remark == null ? new Note("Finished", 3) : new Note(remark, 0), true);
	}

	private void finish(Note note, boolean ok) {
		Flow f = flow;
		if (phantom != null) closeMenu();
		else if (!clicks.isEmpty() && Minecraft.getInstance().player != null) finishInventoryClicks(Minecraft.getInstance(), Minecraft.getInstance().player);
		flow = null;
		walk = null;
		node = null;
		phase = Phase.BEGIN;
		notes.put(f.id, note);
		double every = f.everyMinutes();
		if (every > 0) nextAt.put(f.id, System.currentTimeMillis() + Math.max(5_000, Math.round(every * 60_000)));
		else if (f.enabled) {
			f.enabled = false;
			AutoDonutConfig.save();
		}
		if (ok) fails.remove(f.id);
	}

	/** Ends this run without calling it a failure: there just wasn't enough to work with. */
	private void nothingToDo(String why) {
		finish(new Note(why, 0), true);
	}

	private void fail(String why) {
		Flow f = flow;
		AutoDonut.LOGGER.warn("[AutoDonut] Flow {} stopped at {}: {}", f.name, node == null ? "?" : node.kind, why);
		finish(new Note(why, 2), false);
		LocalPlayer player = Minecraft.getInstance().player;
		if (f.everyMinutes() > 0 && fails.merge(f.id, 1, Integer::sum) >= MAX_FAILS) {
			f.enabled = false;
			AutoDonutConfig.save();
			if (player != null) AutoAuctionController.notifyPlayer(player, "Flow \"" + f.name + "\" turned off after " + MAX_FAILS + " failed runs: " + why + ".");
		} else if (player != null) {
			AutoAuctionController.notifyPlayer(player, "Flow \"" + f.name + "\" stopped: " + why + ".");
		}
	}

	/** This step didn't work out: once more from the start, up to three times. */
	private void retry(String why) {
		if (++tries >= MAX_TRIES) fail(why);
		else restart();
	}

	/** Time for the server to answer or to correct us. */
	private static long settle() {
		LocalPlayer p = Minecraft.getInstance().player;
		var info = p == null ? null : p.connection.getPlayerInfo(p.getUUID());
		return 250 + 2L * Math.min(1500, info == null ? 0 : Math.max(0, info.getLatency()));
	}

	private static Predicate<ItemStack> is(String id) {
		return s -> !s.isEmpty() && ItemIndex.idOf(s.getItem()).equals(id);
	}

	/** Not enchanted, renamed, damaged or filled: what a plain market price is for. */
	private static Predicate<ItemStack> plain(String id) {
		return is(id).and(s -> s.getComponentsPatch().isEmpty());
	}

	/** Counts the 36 inventory slots (not armour or the off hand). */
	private static int count(LocalPlayer player, Predicate<ItemStack> which) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = player.getInventory().getItem(i);
			if (which.test(s)) n += s.getCount();
		}
		return n;
	}

	private void step(Minecraft mc, LocalPlayer player, long now) {
		String id = node.get("item");
		String name = BlockKind.item(node);
		switch (node.kind) {
			case START -> advance();
			case COUNT -> {
				walk.vars.put(node.get("name"), (double) count(player, is(id)));
				advance();
			}
			case MATH -> {
				walk.vars.put(node.get("name"), walk.number(node, "value", 0));
				advance();
			}
			case IF -> advance(walk.compare(node) ? 0 : 1);
			case TELL -> {
				AutoAuctionController.notifyPlayer(player, walk.fill(node.get("text")));
				advance();
			}
			case WAIT -> {
				if (phase == Phase.BEGIN) {
					target = (int) Math.max(0, Math.min(86_400, walk.number(node, "seconds", 0)));
					stepSince = now;
					phase = Phase.WORK;
				}
				waiting = true;
				long left = stepSince + target * 1000L - now;
				status = "Waiting " + time(Math.max(0, left));
				if (left <= 0) advance();
			}
			case MARKET -> {
				status = "Checking the price of " + name;
				var q = MarketWatch.get().quote(ItemIndex.byId(id).stack());
				if (q != null) {
					walk.vars.put(node.get("name"), Math.max(0, node.get("from").equals("Middle") ? q.middle() : q.lowest()));
					advance();
				} else if (now - lastMovedAt < STILL_MS || mc.gui.screen() != null) {
					status = "Stand still to check the price of " + name;
					stepSince = now;
				} else if (now - stepSince > 90_000) {
					fail("couldn't read the price of " + name + " on /ah");
				}
			}
			case TAKE, STORE, CRAFT -> menuStep(mc, player, now, id, name);
			case LIST -> listStep(mc, player, now, id, name);
		}
	}

	// ---- chests and tables ----

	private void menuStep(Minecraft mc, LocalPlayer player, long now, String id, String name) {
		Spot spot = Spot.parse(node.get("at"));
		String what = spot.name().toLowerCase(java.util.Locale.ROOT);
		int have = count(player, is(id));
		switch (phase) {
			case BEGIN -> {
				if (target < 0) {
					int amount = walk.amount(node);
					if (amount == 0) {
						advance();
						return;
					}
					madeBefore = have;
					if (node.kind == BlockKind.STORE) {
						int keep = (int) Math.max(0, walk.number(node, "keep", 0));
						if (amount != Integer.MAX_VALUE && have - keep < amount) {
							nothingToDo("Not enough " + name + " to store (" + Math.max(0, have - keep) + " of " + amount + ")");
							return;
						}
						target = amount == Integer.MAX_VALUE ? Math.min(have, keep) : have - amount;
						if (target >= have) {
							advance();
							return;
						}
					} else {
						target = amount == Integer.MAX_VALUE ? Integer.MAX_VALUE : have + amount;
					}
				}
				status = switch (node.kind) {
					case TAKE -> "Taking " + name;
					case STORE -> "Storing " + name;
					default -> "Crafting " + name;
				};
				BlockHitResult hit = aim(mc, player, spot);
				if (hit == null) {
					fail(!spot.in(mc.level) ? "the " + what + " is in another world"
							: !player.isWithinBlockInteractionRange(spot.pos(), 0) ? "the " + what + " is out of reach" : "something is in the way of the " + what);
					return;
				}
				player.lookAt(EntityAnchorArgument.Anchor.EYES, hit.getLocation());
				phase = Phase.LOOK;
				until = now + 150;
			}
			case LOOK -> {
				BlockHitResult hit = aim(mc, player, spot);
				if (hit == null) {
					retry("couldn't reach the " + what);
					return;
				}
				phase = Phase.OPENING;
				until = now + 3_000 + settle();
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
			}
			case OPENING -> {
				if (phantom != null) {
					phase = Phase.WORK;
					clicks.clear();
					stuck = 0;
					placed = 0;
					lastCount = -1;
					// The contents follow right after the menu.
					until = now + settle();
				} else if (now > until) {
					retry("the " + what + " didn't open");
				}
			}
			case WORK, CRAFTED -> {
				if (!open(player)) {
					retry("the " + what + " closed");
					return;
				}
				if (node.kind == BlockKind.CRAFT) craft(mc, player, now, id, name, have);
				else move(mc, player, now, id, name, have);
			}
			case SETTLE -> {
				closeMenu();
				phase = Phase.CLOSED;
				until = now + settle();
			}
			case CLOSED -> {
				boolean ok = node.kind == BlockKind.STORE ? have <= target : have >= target;
				if (ok) advance();
				else retry("the server didn't accept every " + name + " (" + have + " instead of " + target + ")");
			}
			default -> restart();
		}
	}

	private boolean open(LocalPlayer player) {
		return phantom instanceof AbstractContainerScreen<?> c && c.getMenu() == player.containerMenu;
	}

	/** Where to click the block from here, or null when it's out of reach or behind something. */
	private static BlockHitResult aim(Minecraft mc, LocalPlayer player, Spot spot) {
		if (!spot.in(mc.level) || !player.isWithinBlockInteractionRange(spot.pos(), 0)) return null;
		Vec3 eye = player.getEyePosition();
		Vec3 centre = Vec3.atCenterOf(spot.pos());
		for (int i = -1; i < 6; i++) {
			Vec3 to = centre;
			if (i >= 0) {
				Direction d = Direction.values()[i];
				to = centre.add(d.getStepX() * 0.4, d.getStepY() * 0.4, d.getStepZ() * 0.4);
			}
			Vec3 end = to.add(to.subtract(eye).normalize().scale(0.3));
			BlockHitResult hit = mc.level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(spot.pos())
					&& hit.getLocation().distanceTo(eye) <= player.blockInteractionRange()) return hit;
		}
		return null;
	}

	/** One click per tick between the chest and the inventory until the count is right. */
	private void move(Minecraft mc, LocalPlayer player, long now, String id, String name, int have) {
		AbstractContainerMenu menu = player.containerMenu;
		if (sendClick(mc, menu)) return;
		int split = menu.slots.size() - 36;
		boolean take = node.kind == BlockKind.TAKE;
		Predicate<ItemStack> which = is(id);
		if (take) {
			int keep = (int) Math.max(0, walk.number(node, "keep", 0));
			int there = 0;
			for (int i = 0; i < split; i++) if (which.test(menu.getSlot(i).getItem())) there += menu.getSlot(i).getItem().getCount();
			there = Math.max(0, there - keep);
			if (target == Integer.MAX_VALUE) {
				if (there == 0) {
					nothingToDo("No " + name + " in the chest");
					return;
				}
				target = have + there;
			} else if (there < target - have) {
				nothingToDo("Not enough " + name + " in the chest (" + there + " of " + (target - have) + ")");
				return;
			}
		}
		int need = take ? target - have : have - target;
		if (need <= 0) {
			phase = Phase.SETTLE;
			until = now + settle();
			return;
		}
		stuck = have == lastCount ? stuck + 1 : 0;
		lastCount = have;
		int from = take ? 0 : split, to = take ? split : menu.slots.size();
		int source = -1;
		for (int i = from; i < to; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			// Whole stacks first; one bigger than needed is split at the end.
			if (which.test(s) && (source < 0 || (s.getCount() <= need && menu.getSlot(source).getItem().getCount() > need))) source = i;
		}
		if (source < 0) {
			retry("the " + name + " moved");
			return;
		}
		String full = take ? "your inventory is full" : "the chest is full";
		if (stuck > 1) {
			fail(full);
			return;
		}
		ItemStack s = menu.getSlot(source).getItem();
		if (s.getCount() <= need) {
			InventoryActions.quickMove(mc, menu.containerId, source);
			return;
		}
		int dest = room(menu, take ? split : 0, take ? menu.slots.size() : split, s, need, -1);
		if (dest < 0) {
			fail(full);
			return;
		}
		queueMove(source, s.getCount(), dest, need);
		sendClick(mc, menu);
	}

	private boolean sendClick(Minecraft mc, AbstractContainerMenu menu) {
		int[] c = clicks.poll();
		if (c == null) return false;
		InventoryActions.click(mc, menu.containerId, c[0], c[1]);
		return true;
	}

	/** A slot with room for this many more: one already holding the item, else an empty one. */
	private static int room(AbstractContainerMenu menu, int from, int to, ItemStack s, int count, int not) {
		int empty = -1;
		for (int i = from; i < to; i++) {
			if (i == not) continue;
			ItemStack in = menu.getSlot(i).getItem();
			if (in.isEmpty()) {
				if (empty < 0 && menu.getSlot(i).mayPlace(s)) empty = i;
			} else if (ItemStack.isSameItemSameComponents(in, s) && in.getMaxStackSize() - in.getCount() >= count) return i;
		}
		return empty;
	}

	/** The fewest clicks that move {@code count} of the {@code has} items in a slot to another. */
	private void queueMove(int source, int has, int dest, int count) {
		clicks.add(new int[] { source, 0 });
		if (count >= has) {
			clicks.add(new int[] { dest, 0 });
		} else if (count <= has - count) {
			for (int i = 0; i < count; i++) clicks.add(new int[] { dest, 1 });
			clicks.add(new int[] { source, 0 });
		} else {
			for (int i = 0; i < has - count; i++) clicks.add(new int[] { source, 1 });
			clicks.add(new int[] { dest, 0 });
		}
	}

	// ---- crafting ----

	private static List<RecipeDisplayEntry> recipes(LocalPlayer player, String id) {
		var ctx = SlotDisplayContext.fromLevel(player.level());
		return player.getRecipeBook().getCollections().stream().flatMap(c -> c.getRecipes().stream())
				.filter(r -> r.display() instanceof ShapedCraftingRecipeDisplay || r.display() instanceof ShapelessCraftingRecipeDisplay)
				.filter(r -> r.resultItems(ctx).stream().anyMatch(is(id))).distinct().toList();
	}

	/** Fills the grid through the recipe book, takes the result, and repeats until there are enough. */
	private void craft(Minecraft mc, LocalPlayer player, long now, String id, String name, int have) {
		if (!(player.containerMenu instanceof CraftingMenu menu)) {
			fail("that isn't a crafting table");
			return;
		}
		if (phase == Phase.CRAFTED) {
			// The last batch was taken: did it arrive?
			if (have <= lastCount) {
				if (++stuck > 1) {
					fail("your inventory is full");
					return;
				}
			} else {
				stuck = 0;
			}
			phase = Phase.WORK;
			placed = 0;
		}
		boolean all = target == Integer.MAX_VALUE;
		ItemStack result = menu.getResultSlot().getItem();
		if (placed == 0) {
			if (!all && have >= target) {
				phase = Phase.SETTLE;
				return;
			}
			List<RecipeDisplayEntry> known = recipes(player, id);
			if (known.isEmpty()) {
				fail("you haven't unlocked a crafting recipe for " + name);
				return;
			}
			StackedItemContents contents = new StackedItemContents();
			player.getInventory().fillStackedContents(contents);
			menu.fillCraftSlotsStackedContents(contents);
			RecipeDisplayEntry recipe = known.stream().filter(r -> r.canCraft(contents)).findFirst().orElse(null);
			if (recipe == null) {
				if (all && have > madeBefore) {
					target = have;
					phase = Phase.SETTLE;
				} else {
					nothingToDo(have > madeBefore ? "Ran out of ingredients for " + name + " after making " + (have - madeBefore)
							: "Missing ingredients for " + name);
				}
				return;
			}
			int each = Math.max(1, recipe.resultItems(SlotDisplayContext.fromLevel(player.level())).get(0).getCount());
			int times = all ? 64 : Math.min(64, (target - have + each - 1) / each);
			lastCount = have;
			placed = times;
			// "Fill everything" for full batches, one click per craft otherwise.
			if (all) mc.gameMode.handlePlaceRecipe(menu.containerId, recipe.id(), true);
			else for (int i = 0; i < times; i++) mc.gameMode.handlePlaceRecipe(menu.containerId, recipe.id(), false);
			until = now + settle();
			stepSince = now;
			return;
		}
		if (!is(id).test(result)) {
			if (now - stepSince > 3_000 + settle()) retry("the crafting table didn't take the recipe for " + name);
			return;
		}
		if (!all) {
			int sets = menu.getInputGridSlots().stream().map(Slot::getItem).filter(s -> !s.isEmpty()).mapToInt(ItemStack::getCount).min().orElse(0);
			if (sets > placed) {
				retry("the crafting table held too much");
				return;
			}
		}
		InventoryActions.quickMove(mc, menu.containerId, menu.slots.indexOf(menu.getResultSlot()));
		phase = Phase.CRAFTED;
		until = now + settle();
	}

	// ---- listing ----

	/** The menu slot (own inventory) of an inventory index. */
	private static int menuSlot(int index) {
		return index < 9 ? index + 36 : index;
	}

	private void listStep(Minecraft mc, LocalPlayer player, long now, String id, String name) {
		AutoAuctionController auction = AutoAuctionController.get();
		Inventory inv = player.getInventory();
		if (phase == Phase.SELLING) {
			status = "Listing " + name;
			if (auction.quickSelling()) return;
			if (auction.listedThisSession() > soldBefore) advance();
			else fail("the auction house didn't take the " + name);
			return;
		}
		if (AuctionSlots.get().pending() || AuctionSlots.get().full()) {
			// Let the slots be counted, or a slot come free, before touching the inventory.
			finishInventoryClicks(mc, player);
			phase = Phase.BEGIN;
			waiting = true;
			status = AuctionSlots.get().full() ? "Waiting for a free auction slot" : "Checking your auction slots";
			return;
		}
		if (sendClick(mc, player.inventoryMenu)) return;
		int max = ItemIndex.byId(id).stack().getMaxStackSize();
		Predicate<ItemStack> which = plain(id);
		if (phase == Phase.BEGIN) {
			int amount = walk.amount(node);
			double price = walk.number(node, "price", 0), floor = walk.number(node, "floor", 0);
			if (price <= 0) {
				nothingToDo("No price for " + name + ", so it wasn't listed");
				return;
			}
			if (amount == 0 || price < floor) {
				if (amount != 0) remark = name + " held back, the price is too low";
				advance();
				return;
			}
			int have = count(player, which);
			target = amount == Integer.MAX_VALUE ? Math.min(max, have) : amount;
			if (target > max) {
				fail("one listing holds at most " + max + " " + name);
				return;
			}
			if (have == 0 || have < target) {
				nothingToDo("Not enough " + name + " to list (" + have + (amount == Integer.MAX_VALUE ? ")" : " of " + target + ")"));
				return;
			}
			phase = Phase.WORK;
			stuck = 0;
		}
		status = "Preparing " + target + " " + name;
		if (phase == Phase.GATHERED) {
			ItemStack s = inv.getItem(listSlot);
			if (!which.test(s) || s.getCount() != target) {
				retry("the server didn't accept the stack of " + name);
				return;
			}
			long total = Math.max(1, (long) Math.floor(walk.number(node, "price", 0) * target + 1e-6));
			soldBefore = auction.listedThisSession();
			phase = Phase.SELLING;
			auction.quickList(listSlot, s, total);
			return;
		}
		// WORK: bring exactly the right number together in one slot.
		int best = -1, bigger = -1;
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.getItem(i);
			if (!which.test(s)) continue;
			if (s.getCount() == target) {
				listSlot = i;
				phase = Phase.GATHERED;
				until = now + (stuck == 0 ? 0 : settle());
				return;
			}
			if (s.getCount() > target) bigger = i;
			else if (best < 0 || s.getCount() > inv.getItem(best).getCount()) best = i;
		}
		if (++stuck > 40) {
			fail("couldn't put a stack of " + name + " together");
			return;
		}
		if (bigger >= 0) {
			int empty = inv.getFreeSlot();
			if (empty < 0 && best < 0) {
				fail("your inventory is full, there's no room to split a stack");
				return;
			}
			int has = inv.getItem(bigger).getCount();
			// Into a free slot, or top up the part stack.
			if (empty >= 0) queueMove(menuSlot(bigger), has, menuSlot(empty), target);
			else queueMove(menuSlot(bigger), has, menuSlot(best), Math.min(has, target - inv.getItem(best).getCount()));
		} else {
			for (int i = 0; i < 36; i++) {
				ItemStack s = inv.getItem(i);
				if (i == best || !which.test(s)) continue;
				queueMove(menuSlot(i), s.getCount(), menuSlot(best), Math.min(s.getCount(), target - inv.getItem(best).getCount()));
				break;
			}
		}
	}
}
