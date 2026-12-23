package com.autodonut.client.ui.widget;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

import com.autodonut.client.auction.AutoAuctionController;
import com.autodonut.client.auction.ItemIndex;
import com.autodonut.client.config.AuctionRule;
import com.autodonut.client.config.AutoDonutConfig;
import com.autodonut.client.config.PriceFormat;
import com.autodonut.client.config.PriceMode;
import com.autodonut.client.ui.Anim;
import com.autodonut.client.ui.Ui;
import com.autodonut.client.ui.UiSounds;

/**
 * The auction desk: one row per Auto Auction item, in the order they are sold. Each row shows the
 * stock in the inventory, the price rule and what is happening with the item right now.
 */
public class AuctionDesk extends Widget {
	private static final int HEAD_H = 13;
	private static final int ROW_H = 28;
	private static final int GAP = 3;
	private static final int ORDER_W = 24;

	private final List<AuctionRule> rules;
	private final Consumer<AuctionRule> onEdit;
	private final Runnable onAdd;
	private final Consumer<AuctionRule> onToggled;
	private final BooleanSupplier locked;
	private final Map<Object, Anim> hovers = new IdentityHashMap<>();
	private final Map<AuctionRule, Anim> knobs = new IdentityHashMap<>();
	/** Row positions glide when the order changes. */
	private final Map<AuctionRule, Anim> places = new IdentityHashMap<>();
	private final Object addKey = new Object();
	private final Anim scroll = new Anim(0, 20);
	private float scrollTarget;

	public AuctionDesk(List<AuctionRule> rules, Consumer<AuctionRule> onEdit, Runnable onAdd,
			Consumer<AuctionRule> onToggled, BooleanSupplier locked) {
		this.rules = rules;
		this.onEdit = onEdit;
		this.onAdd = onAdd;
		this.onToggled = onToggled;
		this.locked = locked;
	}

	private int contentHeight() {
		return (rules.size() + 1) * (ROW_H + GAP) - GAP;
	}

	private int maxScroll() {
		return Math.max(0, contentHeight() - (h - HEAD_H));
	}

	private int rowW() {
		return w - (maxScroll() > 0 ? 6 : 0);
	}

	private int rowY(int i) {
		return y + HEAD_H + i * (ROW_H + GAP) - Math.round(scroll.get());
	}

	/** Column starts: price, stock, state. */
	private int priceX() {
		return x + Math.round(rowW() * 0.36f);
	}

	private int stockX() {
		return x + Math.round(rowW() * 0.57f);
	}

	private int stateX() {
		return x + Math.round(rowW() * 0.67f);
	}

	private int toggleX() {
		return x + rowW() - ToggleSwitch.WIDTH - 6;
	}

	@Override
	protected boolean hoverSound() {
		return false;
	}

	@Override
	protected void draw(Ui ui, int mx, int my) {
		scrollTarget = Math.max(0, Math.min(maxScroll(), scrollTarget));
		scroll.set(scrollTarget);
		scroll.update(ui.dt);
		int muted = ui.theme.textMuted();
		ui.text("Item", x + ORDER_W + 4, y + 1, muted);
		ui.text("Price", priceX(), y + 1, muted);
		ui.text("Stock", stockX(), y + 1, muted);
		ui.text("Right now", stateX(), y + 1, muted);

		int top = y + HEAD_H;
		ui.scissor(x, top, x + w, y + h);
		for (int i = 0; i <= rules.size(); i++) {
			AuctionRule rule = i < rules.size() ? rules.get(i) : null;
			int ry = rowY(i);
			if (rule != null) {
				int index = i;
				Anim place = places.computeIfAbsent(rule, r -> new Anim(index, 16));
				place.set(i);
				ry += Math.round((place.update(ui.dt) - i) * (ROW_H + GAP));
			}
			if (ry + ROW_H < top || ry > y + h) continue;
			boolean over = rowAtAny(mx, my) == i;
			Anim hv = hovers.computeIfAbsent(rule == null ? addKey : rule, k -> new Anim(0, 16));
			if (over && hv.target() < 0.5f) UiSounds.hover();
			hv.set(over ? 1 : 0);
			hv.update(ui.dt);
			if (rule == null) drawAdd(ui, ry, hv.get());
			else drawRow(ui, rule, i, ry, hv.get(), over ? mx : -1, my);
		}
		ui.endScissor();

		if (maxScroll() > 0) {
			int view = h - HEAD_H;
			int barH = Math.max(16, view * view / contentHeight());
			int barY = top + Math.round((view - barH) * (scroll.get() / maxScroll()));
			ui.fill(x + w - 2, top, x + w, y + h, ui.theme.sidebar());
			ui.fill(x + w - 2, barY, x + w, barY + barH, ui.theme.track());
		}
	}

	private void drawRow(Ui ui, AuctionRule rule, int i, int ry, float hv, int mx, int my) {
		int rw = rowW();
		boolean off = locked.getAsBoolean();
		boolean ready = rule.isComplete();
		boolean live = ready && rule.enabled && !off;
		int bg = Anim.lerpColor(ui.theme.surface(), ui.theme.surfaceHover(), hv);
		ui.round(x, ry, rw, ROW_H, 3, bg);
		if (hv > 0.01f) ui.outline(x, ry, rw, ROW_H, 1, Anim.lerpColor(bg, ui.theme.accent(), hv));
		int l1 = ry + 5;
		int l2 = ry + 16;
		int muted = ui.theme.textMuted();

		// Order: the number, and arrows to move the item while the mouse is on it.
		String number = Integer.toString(i + 1);
		if (hv > 0.5f && rules.size() > 1) {
			boolean onOrder = mx >= x && mx < x + ORDER_W;
			if (i > 0) arrow(ui, x + 12, ry + 5, true, onOrder && my < ry + ROW_H / 2 ? ui.theme.accent() : muted);
			if (i < rules.size() - 1) arrow(ui, x + 12, ry + 18, false, onOrder && my >= ry + ROW_H / 2 ? ui.theme.accent() : muted);
		} else {
			ui.textCentered(number, x + 12, ry + (ROW_H - ui.lineHeight()) / 2 + 1, live ? ui.theme.accent() : muted);
		}

		ItemIndex.Entry entry = rule.hasItems() ? ItemIndex.entryFor(rule.items.get(0)) : null;
		int nameX = x + ORDER_W + 4;
		if (entry != null) {
			ui.entryIcon(entry, nameX, ry + 6);
			nameX += 21;
		}
		int nameW = priceX() - nameX - 6;
		String name = entry == null ? "No item" : entry.name() + (rule.items.size() > 1 ? " +" + (rule.items.size() - 1) : "");
		ui.text(ui.trim(name, nameW), nameX, l1, ui.theme.text());
		ui.text(ui.trim(rule.quantityText(), nameW), nameX, l2, muted);

		int priceW = stockX() - priceX() - 6;
		if (rule.price() > 0) {
			boolean fixed = rule.priceMode == PriceMode.FIXED;
			ui.text(ui.trim(rule.priceRuleText(), priceW), priceX(), l1, ui.theme.text());
			ui.text(ui.trim(fixed ? "per stack" : "min $" + PriceFormat.format(rule.price()), priceW), priceX(), l2, muted);
		} else {
			ui.text(ui.trim("Set price", priceW), priceX(), l1, ui.theme.danger());
		}

		int stock = stock(rule);
		ui.text(stock < 0 ? "-" : Integer.toString(stock), stockX(), l1, stock > 0 ? ui.theme.text() : muted);

		AutoAuctionController.Note note = live ? AutoAuctionController.get().note(rule) : null;
		String state;
		String detail = "";
		int color;
		if (!ready) {
			state = "Not set up";
			color = ui.theme.danger();
		} else if (off) {
			state = "Offline";
			color = muted;
		} else if (!rule.enabled) {
			state = "Off";
			color = muted;
		} else if (stock == 0 && (note == null || note.tone() != 3)) {
			state = "No stock";
			color = muted;
		} else if (note != null) {
			state = note.text();
			detail = note.detail();
			color = note.tone() == 3 ? ui.theme.success() : note.tone() == 2 ? Ui.WARNING : ui.theme.accent();
		} else {
			state = stock < rule.leastAmount() && stock >= 0 ? "Needs " + rule.leastAmount() : "Ready";
			color = stock < rule.leastAmount() ? muted : ui.theme.success();
		}
		int stateW = toggleX() - stateX() - 6;
		ui.text(ui.trim(state, stateW), stateX(), detail.isEmpty() ? ry + (ROW_H - ui.lineHeight()) / 2 + 1 : l1, color);
		if (!detail.isEmpty()) ui.text(ui.trim(detail, stateW), stateX(), l2, muted);

		Anim knob = knobs.computeIfAbsent(rule, r -> new Anim(r.enabled ? 1 : 0, 18));
		knob.set(rule.enabled && !off ? 1 : 0);
		float base = ui.alpha;
		if (off) ui.alpha = base * 0.4f;
		ToggleSwitch.paint(ui, toggleX(), ry + (ROW_H - ToggleSwitch.HEIGHT) / 2, Anim.easeInOut(knob.update(ui.dt)), 0);
		ui.alpha = base;
	}

	private static void arrow(Ui ui, int cx, int ay, boolean up, int color) {
		for (int r = 0; r < 4; r++) {
			int half = up ? r : 3 - r;
			ui.fill(cx - half, ay + r, cx + half + 1, ay + r + 1, color);
		}
	}

	/** Items of this rule in the inventory slots Auto Auction uses, or -1 outside a world. */
	private static int stock(AuctionRule rule) {
		var player = Minecraft.getInstance().player;
		if (player == null) return -1;
		int end = AutoDonutConfig.get().inventoryItems == 1 ? 9 : 36;
		int n = 0;
		for (int i = 0; i < end; i++) {
			ItemStack s = player.getInventory().getItem(i);
			if (!s.isEmpty() && rule.itemMatches(ItemIndex.idOf(s.getItem()), ItemIndex.tagsOf(s))) n += s.getCount();
		}
		return n;
	}

	private void drawAdd(Ui ui, int ry, float hv) {
		int rw = rowW();
		if (hv > 0.01f) ui.round(x, ry, rw, ROW_H, 3, (ui.theme.surface() & 0x00FFFFFF) | (Math.round(hv * 0xAA) << 24));
		ui.dashed(x, ry, rw, ROW_H, Anim.lerpColor(ui.theme.border(), ui.theme.accent(), hv));
		ui.textCentered(rules.isEmpty() ? "+ Add the first item to sell" : "+ Add item", x + rw / 2, ry + (ROW_H - ui.lineHeight()) / 2 + 1,
				Anim.lerpColor(ui.theme.textMuted(), ui.theme.accent(), hv));
	}

	/** Row under the mouse, the add row included, or -1. */
	private int rowAtAny(double mx, double my) {
		if (!contains(mx, my) || my < y + HEAD_H || mx >= x + rowW()) return -1;
		for (int i = 0; i <= rules.size(); i++) {
			int ry = rowY(i);
			if (my >= ry && my < ry + ROW_H) return i;
		}
		return -1;
	}

	/** Index of the item row under the mouse, or -1. */
	public int cardAt(double mx, double my) {
		int i = rowAtAny(mx, my);
		return i < rules.size() ? i : -1;
	}

	@Override
	public boolean mouseClicked(double mx, double my) {
		int i = rowAtAny(mx, my);
		if (i < 0) return false;
		if (i == rules.size()) {
			UiSounds.click();
			onAdd.run();
			return true;
		}
		AuctionRule rule = rules.get(i);
		if (mx >= toggleX() - 4) {
			if (locked.getAsBoolean()) return true;
			rule.enabled = !rule.enabled;
			UiSounds.toggle(rule.enabled);
			onToggled.accept(rule);
		} else if (mx < x + ORDER_W && rules.size() > 1) {
			move(rules, i, my < rowY(i) + ROW_H / 2.0 ? -1 : 1);
		} else {
			UiSounds.click();
			onEdit.accept(rule);
		}
		return true;
	}

	/** Moves an item up (-1) or down (1) in the selling order. */
	public static void move(List<AuctionRule> rules, int i, int by) {
		int to = i + by;
		if (i < 0 || to < 0 || to >= rules.size()) return;
		java.util.Collections.swap(rules, i, to);
		UiSounds.click();
		AutoDonutConfig.save();
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double amount) {
		if (!contains(mx, my) || maxScroll() == 0) return false;
		scrollTarget -= (float) amount * 20;
		return true;
	}
}
