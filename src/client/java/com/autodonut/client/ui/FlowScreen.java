package com.autodonut.client.ui;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.Gson;
import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import com.autodonut.client.auction.ItemIndex;
import com.autodonut.client.config.AutoDonutConfig;
import com.autodonut.client.flow.BlockKind;
import com.autodonut.client.flow.Flow;
import com.autodonut.client.flow.FlowRunner;
import com.autodonut.client.flow.FlowWalk;
import com.autodonut.client.flow.Spot;
import com.autodonut.client.ui.widget.Segmented;
import com.autodonut.client.ui.widget.TextField;
import com.autodonut.client.ui.widget.UiButton;
import com.autodonut.client.ui.widget.Widget;

/**
 * The flow editor: a holographic canvas of blocks and glowing wires, the blocks to add on the left
 * and the settings of the chosen block on the right.
 */
public final class FlowScreen extends Screen {
	private static final Gson GSON = new Gson();
	private static final int BAR = 26, LEFT = 110, RIGHT = 158, FOOT = 20;
	private static final int NW = 118, NH = 42, HEAD = 14;
	private static final int CYAN = 0xFF7FE9FF, VIOLET = 0xFFB79BFF, PINK = 0xFFFF8FC8, SELECT = 0xFFFFD36B;
	private static final int INK = 0xFFF4FBFF, SOFT = 0xFFB9C6DA;
	private static final long TEST_STEP_MS = 1_200;

	private final Flow flow;
	private final Screen parent;
	private final Ui ui = new Ui();
	private final List<Widget> widgets = new ArrayList<>();
	private final Deque<String> undo = new ArrayDeque<>();
	private EditBox inputSink;
	private float uiScale = 1;
	private int vw, vh;
	private float panX = 20, panY = 40, zoom = 1;
	private boolean placed;
	private String selected;
	private Flow.Wire selectedWire;
	private boolean rebuild = true;
	private long lastFrame = System.nanoTime();
	private String message = "Click a block to set it up. Drag from a right dot to a left dot to connect two.";
	private boolean messageBad;

	/** What the mouse is dragging: a block, the canvas, or a wire from an output. */
	private Flow.Node dragNode;
	private double grabX, grabY;
	private boolean panning, moved;
	private String beforeDrag;
	private Flow.Node wireFrom;
	private int wirePort;
	private double mouseX, mouseY;

	private TextField itemField;
	private String itemKey;
	private List<ItemIndex.Entry> results = List.of();
	private String editingField;

	private List<FlowWalk.Step> test;
	private long testAt;
	/** Problems per block, worked out again after each change. */
	private final Map<String, String> problems = new HashMap<>();
	private final Set<String> loose = new HashSet<>();

	public FlowScreen(Flow flow, Screen parent) {
		super(Component.literal("Flow editor"));
		this.flow = flow;
		this.parent = parent;
	}

	public FlowScreen select(Flow.Node n) {
		selected = n.id;
		return this;
	}

	@Override
	protected void init() {
		int fbW = minecraft.getWindow().getWidth(), fbH = minecraft.getWindow().getHeight();
		int guiScale = Math.max(1, Math.round(fbW / (float) width));
		int n = Math.max(1, Math.min(guiScale, Math.min(fbW / 600, fbH / 330)));
		uiScale = n / (float) guiScale;
		vw = Math.round(width / uiScale);
		vh = Math.round(height / uiScale);
		ui.font = font;
		ui.theme = Theme.current(AutoDonutConfig.get());
		inputSink = new EditBox(font, -2000, -2000, 10, 10, null, Component.empty());
		addWidget(inputSink);
		if (!placed) fit();
		placed = true;
		changed();
		build();
	}

	/** Width of the settings panel: away while nothing is selected, except to explain an empty flow. */
	private int right() {
		return selected() == null && flow.nodes.size() > 1 ? 0 : RIGHT;
	}

	/** Shows the whole flow, never larger than life. */
	private void fit() {
		int x1 = Integer.MAX_VALUE, y1 = Integer.MAX_VALUE, x2 = 0, y2 = 0;
		for (Flow.Node n : flow.nodes) {
			x1 = Math.min(x1, n.x);
			y1 = Math.min(y1, n.y);
			x2 = Math.max(x2, n.x + NW);
			y2 = Math.max(y2, n.y + NH);
		}
		int cw = vw - LEFT - right(), ch = vh - BAR - FOOT;
		if (x1 > x2) {
			panX = 20;
			panY = 20;
			return;
		}
		zoom = Math.max(0.5f, Math.min(1, Math.min((cw - 30f) / (x2 - x1), (ch - 30f) / Math.max(1, y2 - y1))));
		panX = Math.max(15, (cw - (x2 - x1) * zoom) / 2) - x1 * zoom;
		panY = (ch - (y2 - y1) * zoom) / 2 - y1 * zoom;
	}

	// ---- editing ----

	private Flow.Node selected() {
		return selected == null ? null : flow.node(selected);
	}

	private String snapshot() {
		return GSON.toJson(flow);
	}

	private void pushUndo(String state) {
		undo.push(state);
		while (undo.size() > 50) undo.removeLast();
		editingField = null;
	}

	private void undo() {
		if (undo.isEmpty()) {
			say("Nothing to undo.", false);
			return;
		}
		Flow old = GSON.fromJson(undo.pop(), Flow.class);
		flow.name = old.name;
		flow.nodes = old.nodes;
		flow.wires = old.wires;
		edited();
		rebuild = true;
		say("Undone.", false);
	}

	/** After any change: a running flow stops, the test ends, and the checks run again. */
	private void edited() {
		FlowRunner.get().edited(flow);
		test = null;
		changed();
		AutoDonutConfig.save();
	}

	private void changed() {
		problems.clear();
		loose.clear();
		Flow.Node start = flow.start();
		for (Flow.Node n : flow.nodes) {
			String p = flow.problem(n);
			if (p != null) problems.put(n.id, p);
			if (start == null || !flow.leadsTo(start.id, n.id)) loose.add(n.id);
		}
	}

	private void say(String text, boolean bad) {
		message = text;
		messageBad = bad;
	}

	private void add(BlockKind kind) {
		if (kind == BlockKind.START && flow.start() != null) {
			say("A flow has one Start block.", true);
			return;
		}
		Flow.Node from = selected();
		pushUndo(snapshot());
		int x, y;
		if (from != null) {
			// Right after the chosen block, and joined to it.
			x = from.x + 150;
			y = from.y;
		} else {
			x = Math.round(((vw - LEFT - right()) / 2f - panX) / zoom) - NW / 2;
			y = Math.round(((vh - BAR - FOOT) / 2f - panY) / zoom) - NH / 2;
		}
		boolean clash = true;
		while (clash) {
			clash = false;
			for (Flow.Node o : flow.nodes) {
				if (Math.abs(o.x - x) < NW && Math.abs(o.y - y) < NH + 8) {
					y = o.y + NH + 18;
					clash = true;
				}
			}
		}
		Flow.Node n = new Flow.Node(kind, x, y);
		flow.nodes.add(n);
		if (from != null) {
			int port = 0;
			// An If with "yes" in use goes on from "no".
			if (from.kind == BlockKind.IF && flow.wires.stream().anyMatch(w -> w.from.equals(from.id) && w.port == 0)) port = 1;
			flow.toggleWire(from.id, port, n.id);
		}
		selected = n.id;
		edited();
		rebuild = true;
		reveal(n);
		say(kind.about, false);
	}

	private void reveal(Flow.Node n) {
		float left = panX + n.x * zoom, top = panY + n.y * zoom;
		int cw = vw - LEFT - right(), ch = vh - BAR - FOOT;
		if (left + NW * zoom > cw - 10) panX -= left + NW * zoom - cw + 10;
		else if (left < 10) panX += 10 - left;
		if (top + NH * zoom > ch - 10) panY -= top + NH * zoom - ch + 10;
		else if (top < 10) panY += 10 - top;
	}

	private void delete() {
		Flow.Node n = selected();
		if (selectedWire != null) {
			pushUndo(snapshot());
			flow.wires.remove(selectedWire);
			say("Wire removed.", false);
		} else if (n != null) {
			pushUndo(snapshot());
			flow.remove(n);
			say(n.kind.title + " deleted.", false);
		} else {
			say("Choose a block or a wire first.", false);
			return;
		}
		selected = null;
		selectedWire = null;
		edited();
		rebuild = true;
	}

	private void duplicate() {
		Flow.Node n = selected();
		if (n == null || n.kind == BlockKind.START) return;
		pushUndo(snapshot());
		Flow.Node c = new Flow.Node(n.kind, n.x + 16, n.y + NH + 14);
		c.p.putAll(n.p);
		flow.nodes.add(c);
		selected = c.id;
		edited();
		rebuild = true;
	}

	private void set(Flow.Node n, String key, String value) {
		// One undo step per field, not per letter.
		String field = n.id + key;
		if (!field.equals(editingField)) {
			pushUndo(snapshot());
			editingField = field;
		}
		n.p.put(key, value);
		edited();
	}

	private void runTest() {
		String problem = flow.problem();
		if (problem != null) {
			say(problem + ".", true);
			return;
		}
		test = FlowWalk.test(flow);
		testAt = System.currentTimeMillis();
	}

	private void toggleRun() {
		String problem = FlowRunner.get().setEnabled(flow, !flow.enabled);
		if (problem != null) {
			say(problem + ".", true);
			return;
		}
		test = null;
		rebuild = true;
		say(flow.enabled ? "On. It starts once you close this screen and stand still." : "Off.", false);
	}

	// ---- layout ----

	private void build() {
		rebuild = false;
		widgets.clear();
		itemField = null;
		results = List.of();
		TextField name = new TextField("Name this flow", flow.name, 28, c -> true, v -> {
			flow.name = v;
			AutoDonutConfig.save();
		});
		name.bounds(62, 4, 130, 18);
		widgets.add(name);
		int bx = vw - 6;
		String run = flow.enabled ? "Turn off" : "Turn on";
		bx = button(run, UiButton.Style.PRIMARY, this::toggleRun, bx);
		bx = button("Test run", UiButton.Style.SECONDARY, this::runTest, bx);
		bx = button("Undo", UiButton.Style.GHOST, this::undo, bx);
		bx = button("Fit", UiButton.Style.GHOST, this::fit, bx);
		UiButton back = new UiButton("Back", UiButton.Style.SECONDARY, this::onClose);
		back.bounds(6, 4, 50, 18);
		widgets.add(back);

		Flow.Node n = selected();
		if (n == null) return;
		int x = vw - RIGHT + 10, w = RIGHT - 20, y = BAR + 44;
		for (BlockKind.Field f : n.kind.fields) {
			String key = f.key();
			y += 10;
			switch (f.type()) {
				case ITEM -> {
					var entry = ItemIndex.byId(n.get(key));
					itemField = new TextField("Search, e.g. gold ingot", entry == null ? "" : entry.name(), 40, c -> true,
							v -> results = v.isBlank() ? List.of() : ItemIndex.search(v, 6))
							.icon(() -> {
								var e = ItemIndex.byId(n.get(key));
								return e == null ? ItemStack.EMPTY : e.stack();
							}).searchIcon();
					itemKey = key;
					itemField.bounds(x, y, w, 18);
					widgets.add(itemField);
				}
				case BLOCK -> {
					Spot s = Spot.parse(n.get(key));
					widgets.add(new UiButton(ui.trim(s == null ? "Choose in the world" : s.label(), w - 8),
							s == null ? UiButton.Style.PRIMARY : UiButton.Style.SECONDARY, () -> FlowPicker.begin(flow, n, parent)).bounds(x, y, w, 18));
				}
				case CHOICE -> widgets.add(new Segmented(f.options().toArray(String[]::new), () -> Math.max(0, f.options().indexOf(n.get(key))),
						i -> set(n, key, f.options().get(i))).bounds(x, y, w, 18));
				default -> widgets.add(new TextField(f.hint(), n.get(key), f.type() == BlockKind.Type.TEXT ? 120 : 60, c -> true,
						v -> set(n, key, v)).bounds(x, y, w, 18));
			}
			y += 23;
		}
		int half = (w - 6) / 2;
		if (n.kind != BlockKind.START) widgets.add(new UiButton("Copy", UiButton.Style.SECONDARY, this::duplicate).bounds(x, vh - FOOT - 24, half, 18));
		widgets.add(new UiButton("Delete", UiButton.Style.DANGER, this::delete).bounds(x + half + 6, vh - FOOT - 24, half, 18));
	}

	private int button(String label, UiButton.Style style, Runnable action, int right) {
		int w = UiButton.widthFor(ui, label);
		widgets.add(new UiButton(label, style, action).bounds(right - w, 4, w, 18));
		return right - w - 5;
	}

	// ---- drawing ----

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int rawX, int rawY, float delta) {
		if (rebuild) build();
		syncInputFocus();
		long now = System.nanoTime();
		ui.dt = Math.min(0.1f, (now - lastFrame) / 1_000_000_000f);
		lastFrame = now;
		ui.g = g;
		ui.font = font;
		ui.alpha = 1;
		int mx = Math.round(rawX / uiScale), my = Math.round(rawY / uiScale);
		mouseX = mx;
		mouseY = my;
		g.pose().pushMatrix();
		g.pose().scale(uiScale);
		drawCanvas(g, mx, my);
		g.nextStratum();
		drawPanels(g, mx, my);
		g.pose().popMatrix();
	}

	private void drawCanvas(GuiGraphicsExtractor g, int mx, int my) {
		int x1 = LEFT, y1 = BAR, x2 = vw - right(), y2 = vh - FOOT;
		g.fillGradient(0, 0, vw, vh, 0xFF0C1524, 0xFF170F20);
		ui.scissor(x1, y1, x2, y2);
		float grid = 22 * zoom;
		for (float gx = x1 + ((panX % grid) + grid) % grid; gx < x2; gx += grid) ui.fill((int) gx, y1, (int) gx + 1, y2, 0x127FE9FF);
		for (float gy = y1 + ((panY % grid) + grid) % grid; gy < y2; gy += grid) ui.fill(x1, (int) gy, x2, (int) gy + 1, 0x127FE9FF);
		g.nextStratum();
		g.pose().pushMatrix();
		g.pose().translate(x1 + panX, y1 + panY);
		g.pose().scale(zoom);

		Set<Flow.Wire> lit = FlowRunner.get().litWires(flow);
		String active = FlowRunner.get().activeNode(flow);
		if (test != null) {
			int i = (int) ((System.currentTimeMillis() - testAt) / TEST_STEP_MS);
			boolean over = i >= test.size();
			FlowWalk.Step s = test.get(Math.min(i, test.size() - 1));
			lit = s.wires();
			active = over ? null : s.node();
			say(over ? "Test finished: " + s.text() + " Nothing was really done." : "Test " + (i + 1) + "/" + test.size() + ": " + s.text(), false);
		}
		for (Flow.Wire w : flow.wires) {
			Flow.Node a = flow.node(w.from), b = flow.node(w.to);
			if (a == null || b == null) continue;
			wire(g, a.x + NW, portY(a, w.port), b.x, b.y + NH / 2, w == selectedWire ? 2 : lit.contains(w) ? 1 : 0);
		}
		if (wireFrom != null) wire(g, wireFrom.x + NW, portY(wireFrom, wirePort), (float) worldX(mx), (float) worldY(my), 1);
		g.nextStratum();
		for (Flow.Node n : flow.nodes) block(g, n, n.id.equals(active), mx, my);
		g.pose().popMatrix();
		ui.endScissor();
		if (flow.nodes.isEmpty()) ui.textCentered("Add a Start block from the left.", (x1 + x2) / 2, (y1 + y2) / 2, SOFT);
	}

	private static int portY(Flow.Node n, int port) {
		return n.kind.outputs() == 2 ? n.y + (port == 0 ? 20 : 34) : n.y + NH / 2;
	}

	private static float curve(float a, float b, float c, float d, float t) {
		float u = 1 - t;
		return u * u * u * a + 3 * u * u * t * b + 3 * u * t * t * c + t * t * t * d;
	}

	/** A glowing cable whose light runs from cyan over violet to pink. Style 1 = lit, 2 = selected. */
	private void wire(GuiGraphicsExtractor g, float x1, float y1, float x2, float y2, int style) {
		float bend = Math.max(28, Math.abs(x2 - x1) / 2);
		int parts = 18;
		float px = x1, py = y1;
		for (int i = 1; i <= parts; i++) {
			float t = i / (float) parts;
			float x = curve(x1, x1 + bend, x2 - bend, x2, t), y = curve(y1, y1, y2, y2, t);
			int color = style == 2 ? SELECT : t < 0.5f ? Anim.lerpColor(CYAN, VIOLET, t * 2) : Anim.lerpColor(VIOLET, PINK, t * 2 - 1);
			float len = (float) Math.hypot(x - px, y - py);
			g.pose().pushMatrix();
			g.pose().translate(px, py);
			g.pose().rotate((float) Math.atan2(y - py, x - px));
			int l = Math.max(1, (int) Math.ceil(len));
			ui.fill(0, -3, l, 3, (color & 0xFFFFFF) | (style == 0 ? 0x22000000 : 0x55000000));
			ui.fill(0, -1, l, style == 0 ? 0 : 1, (color & 0xFFFFFF) | (style == 0 ? 0xC0000000 : 0xFF000000));
			g.pose().popMatrix();
			px = x;
			py = y;
		}
		// Sparks of light travelling along it.
		int sparks = style == 0 ? 2 : 4;
		float time = (System.currentTimeMillis() % 100_000) / (style == 0 ? 3200f : 1100f);
		for (int i = 0; i < sparks; i++) {
			float t = (time + i / (float) sparks) % 1f;
			int x = Math.round(curve(x1, x1 + bend, x2 - bend, x2, t)), y = Math.round(curve(y1, y1, y2, y2, t));
			ui.fill(x - 2, y - 2, x + 2, y + 1, 0x55EAFFFF);
			ui.fill(x - 1, y - 1, x + 1, y, 0xFFEAFFFF);
		}
	}

	private static int fade(int color, int alpha) {
		return (color & 0xFFFFFF) | alpha << 24;
	}

	private void block(GuiGraphicsExtractor g, Flow.Node n, boolean on, int mx, int my) {
		int c = n.kind.color, x = n.x, y = n.y;
		boolean sel = n.id.equals(selected);
		float base = ui.alpha;
		if (loose.contains(n.id) && !sel) ui.alpha = 0.6f;
		for (int i = on ? 5 : 2; i > 0; i--) ui.round(x - i * 2, y - i * 2, NW + i * 4, NH + i * 4, 4 + i * 2, fade(c, on ? 0x24 : 0x12));
		if (sel) ui.outline(x - 3, y - 3, NW + 6, NH + 6, 1, SELECT);
		// Glass body, then a border that shifts through the hologram colours.
		g.fillGradient(x, y, x + NW, y + NH, ui.c(0xF0162032), ui.c(0xF0101624));
		for (int i = 0; i < 6; i++) {
			int a = x + NW * i / 6, b = x + NW * (i + 1) / 6;
			ui.fill(a, y, b, y + 1, Anim.lerpColor(CYAN, c, i / 5f));
			ui.fill(a, y + NH - 1, b, y + NH, Anim.lerpColor(c, PINK, i / 5f));
		}
		g.fillGradient(x, y + 1, x + 1, y + NH - 1, ui.c(CYAN), ui.c(c));
		g.fillGradient(x + NW - 1, y + 1, x + NW, y + NH - 1, ui.c(c), ui.c(PINK));
		ui.fill(x + 1, y + 1, x + NW - 1, y + HEAD, fade(c, 0x38));
		ui.fill(x + 1, y + HEAD, x + NW - 1, y + HEAD + 1, fade(c, 0x66));
		for (int s = y + HEAD + 4; s < y + NH - 1; s += 4) ui.fill(x + 1, s, x + NW - 1, s + 1, 0x09FFFFFF);
		ui.text(n.kind.title, x + 7, y + 4, c);
		String problem = problems.get(n.id);
		if (problem != null) ui.warningIcon(x + NW - 14, y + 3);
		String[] lines = n.kind.lines(n);
		var item = ItemIndex.byId(n.get("item"));
		int tx = x + 8, room = NW - 16 - (n.kind == BlockKind.IF ? 18 : 0);
		if (item != null) {
			ui.item(item.stack(), x + 6, y + 20);
			tx += 18;
			room -= 18;
		}
		int ty = lines[1].isEmpty() ? y + 24 : y + 18;
		ui.text(ui.trim(lines[0], room), tx, ty, INK);
		ui.text(ui.trim(lines[1], room), tx, ty + 11, problem != null && lines[1].startsWith("No ") ? Ui.WARNING : SOFT);

		if (n.kind != BlockKind.START) port(x, y + NH / 2, c, wireFrom != null && near(mx, my, x, y + NH / 2));
		for (int p = 0; p < n.kind.outputs(); p++) {
			int py = portY(n, p);
			if (n.kind.outputs() == 2) ui.textRight(p == 0 ? "Yes" : "No", x + NW - 7, py - 4, p == 0 ? 0xFF4FD68D : PINK);
			port(x + NW, py, c, (wireFrom == n && wirePort == p) || (wireFrom == null && near(mx, my, x + NW, py)));
		}
		ui.alpha = base;
	}

	private void port(int x, int y, int c, boolean hot) {
		ui.circle(x, y, hot ? 6 : 5, fade(c, 0x40));
		ui.circle(x, y, 3, hot ? SELECT : c);
		ui.circle(x, y, 2, hot ? SELECT : 0xFFDFFAFF);
	}

	private void drawPanels(GuiGraphicsExtractor g, int mx, int my) {
		Theme t = ui.theme;
		ui.fill(0, 0, vw, BAR, t.sidebar());
		ui.fill(0, BAR - 1, vw, BAR, t.border());
		ui.fill(0, BAR, LEFT, vh - FOOT, t.panel());
		ui.fill(LEFT - 1, BAR, LEFT, vh - FOOT, t.border());
		ui.fill(vw - right(), BAR, vw, vh - FOOT, t.panel());
		ui.fill(vw - right(), BAR, vw - right() + 1, vh - FOOT, t.border());
		ui.fill(0, vh - FOOT, vw, vh, t.sidebar());
		ui.fill(0, vh - FOOT, vw, vh - FOOT + 1, t.border());

		FlowRunner.Note live = FlowRunner.get().isRunning(flow) ? FlowRunner.get().note(flow) : null;
		ui.text(ui.trim(live != null ? live.text() : message, vw - 90), 8, vh - FOOT + 7, messageBad && live == null ? Ui.WARNING : t.text());
		ui.textRight(Math.round(zoom * 100) + "%", vw - 8, vh - FOOT + 7, t.textMuted());

		String group = "";
		for (int[] row : palette()) {
			BlockKind k = BlockKind.values()[row[0]];
			if (!k.group.equals(group)) {
				group = k.group;
				ui.text(group, 8, row[1] - 11, t.textMuted());
			}
			boolean over = mx >= 5 && mx < LEFT - 6 && my >= row[1] && my < row[1] + row[2];
			ui.card(5, row[1], LEFT - 11, row[2], 3, over ? t.surfaceHover() : t.surface(), over ? k.color : t.border());
			ui.fill(5, row[1] + 2, 7, row[1] + row[2] - 2, k.color);
			ui.text(ui.trim(k.title, LEFT - 22), 12, row[1] + (row[2] - 8) / 2, t.text());
			if (over) {
				ui.tooltip = k.about;
				ui.tooltipWarning = false;
				ui.tooltipX = mx;
				ui.tooltipY = my;
			}
		}

		Flow.Node n = selected();
		int x = vw - RIGHT + 10, w = RIGHT - 20, y = BAR + 8;
		if (n == null && right() > 0) {
			ui.bold("How it works", x, y, t.text());
			y += 16;
			for (String tip : new String[] { "Click a block on the left to add it.", "Drag from a right dot to a left dot to connect. Do it again to disconnect.",
					"Click a block to set it up.", "Scroll to zoom, drag the background to move around.",
					"Test run shows what would happen without doing anything." }) {
				for (String line : ui.wrap(tip, w)) {
					ui.text(line, x, y, t.textMuted());
					y += 10;
				}
				y += 5;
			}
		} else if (n != null) {
			ui.bold(n.kind.title, x, y, n.kind.color);
			y += 13;
			for (String line : ui.wrap(n.kind.about, w)) {
				ui.text(line, x, y, t.textMuted());
				y += 10;
			}
			y = BAR + 44;
			for (BlockKind.Field f : n.kind.fields) {
				ui.text(f.label(), x, y, t.textMuted());
				y += 33;
			}
			String problem = problems.get(n.id);
			String say = problem != null ? problem : loose.contains(n.id) ? "Not connected to Start, so it doesn't run." : null;
			if (say != null) {
				for (String line : ui.wrap(say, w)) {
					ui.text(line, x, y + 2, Ui.WARNING);
					y += 10;
				}
			} else if (n.kind == BlockKind.MATH || n.kind == BlockKind.IF || n.kind == BlockKind.LIST) {
				for (String line : ui.wrap(n.kind == BlockKind.LIST ? "Only plain items are sold: nothing enchanted, renamed or damaged." : "Use + - * / %, brackets, 1.5k, min, max, round, random, and names from earlier blocks.", w)) {
					if (y > vh - FOOT - 38) break;
					ui.text(line, x, y + 2, t.textMuted());
					y += 10;
				}
			}
		}
		for (Widget widget : widgets) widget.render(ui, mx, my);
		if (resultsVisible()) {
			int ry = itemField.y + 20;
			ui.card(itemField.x, ry, itemField.w, results.size() * 18 + 4, 4, t.surface(), t.accent());
			for (int i = 0; i < results.size(); i++) {
				int iy = ry + 2 + i * 18;
				if (mx >= itemField.x && mx < itemField.x + itemField.w && my >= iy && my < iy + 18) {
					ui.round(itemField.x + 2, iy, itemField.w - 4, 18, 3, t.surfaceHover());
				}
				ui.entryIcon(results.get(i), itemField.x + 4, iy + 1);
				ui.text(ui.trim(results.get(i).name(), itemField.w - 28), itemField.x + 24, iy + 5, t.text());
			}
		}
		ui.drawTooltip(4, 4, vw - 4, vh - 4);
	}

	/** The blocks to add: kind, y, height. Shrinks on small windows. */
	private List<int[]> palette() {
		int kinds = BlockKind.values().length;
		int groups = (int) java.util.Arrays.stream(BlockKind.values()).map(k -> k.group).distinct().count();
		int step = Math.min(20, (vh - BAR - FOOT - 8 - groups * 14) / kinds);
		List<int[]> rows = new ArrayList<>();
		String group = "";
		int y = BAR + 4;
		for (BlockKind k : BlockKind.values()) {
			if (!k.group.equals(group)) {
				group = k.group;
				y += 14;
			}
			rows.add(new int[] { k.ordinal(), y, step - 2 });
			y += step;
		}
		return rows;
	}

	// ---- input ----

	private double worldX(double mx) {
		return (mx - LEFT - panX) / zoom;
	}

	private double worldY(double my) {
		return (my - BAR - panY) / zoom;
	}

	private boolean near(double mx, double my, int px, int py) {
		return Math.hypot(worldX(mx) - px, worldY(my) - py) <= 8;
	}

	private boolean onCanvas(double mx, double my) {
		return mx >= LEFT && mx < vw - right() && my >= BAR && my < vh - FOOT;
	}

	private Flow.Node nodeAt(double mx, double my) {
		double x = worldX(mx), y = worldY(my);
		for (int i = flow.nodes.size() - 1; i >= 0; i--) {
			Flow.Node n = flow.nodes.get(i);
			if (x >= n.x && x < n.x + NW && y >= n.y && y < n.y + NH) return n;
		}
		return null;
	}

	private Flow.Wire wireAt(double mx, double my) {
		double x = worldX(mx), y = worldY(my);
		for (Flow.Wire w : flow.wires) {
			Flow.Node a = flow.node(w.from), b = flow.node(w.to);
			float x1 = a.x + NW, y1 = portY(a, w.port), x2 = b.x, y2 = b.y + NH / 2f, bend = Math.max(28, Math.abs(x2 - x1) / 2);
			for (int i = 0; i <= 40; i++) {
				float t = i / 40f;
				if (Math.hypot(curve(x1, x1 + bend, x2 - bend, x2, t) - x, curve(y1, y1, y2, y2, t) - y) < 5) return w;
			}
		}
		return null;
	}

	private void connect(Flow.Node to) {
		String before = snapshot();
		int wires = flow.wires.size();
		String problem = to == wireFrom ? "A block can't be connected to itself." : flow.toggleWire(wireFrom.id, wirePort, to.id);
		wireFrom = null;
		if (problem != null) {
			say(problem, true);
			return;
		}
		pushUndo(before);
		say(flow.wires.size() > wires ? "Connected." : "Wire removed.", false);
		edited();
		UiSounds.click();
	}

	private boolean resultsVisible() {
		return itemField != null && itemField.isFocused() && !results.isEmpty();
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		double mx = event.x() / uiScale, my = event.y() / uiScale;
		if (resultsVisible() && mx >= itemField.x && mx < itemField.x + itemField.w && my >= itemField.y + 22
				&& my < itemField.y + 22 + results.size() * 18) {
			ItemIndex.Entry e = results.get((int) ((my - itemField.y - 22) / 18));
			UiSounds.click();
			set(selected(), itemKey, e.id());
			rebuild = true;
			return true;
		}
		for (Widget w : widgets) w.setFocused(false);
		if (!onCanvas(mx, my)) {
			for (Widget w : List.copyOf(widgets)) if (w.mouseClicked(mx, my)) {
				// Typing over a chosen item starts a new search.
				if (w == itemField) itemField.setText("");
				return true;
			}
			for (int[] row : palette()) {
				if (mx >= 5 && mx < LEFT - 6 && my >= row[1] && my < row[1] + row[2]) {
					UiSounds.click();
					add(BlockKind.values()[row[0]]);
					return true;
				}
			}
			return true;
		}
		if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
			wireFrom = null;
			return true;
		}
		// Dots first: they stick out over the edge of a block.
		for (int i = flow.nodes.size() - 1; i >= 0; i--) {
			Flow.Node n = flow.nodes.get(i);
			if (wireFrom != null && n.kind != BlockKind.START && near(mx, my, n.x, n.y + NH / 2)) {
				connect(n);
				return true;
			}
			for (int p = 0; p < n.kind.outputs(); p++) {
				if (!near(mx, my, n.x + NW, portY(n, p))) continue;
				boolean same = wireFrom == n && wirePort == p;
				wireFrom = same ? null : n;
				wirePort = p;
				moved = false;
				say(same ? "Cancelled." : "Now drop it on the left dot of another block.", false);
				return true;
			}
		}
		Flow.Node hit = nodeAt(mx, my);
		if (wireFrom != null) {
			if (hit != null) connect(hit);
			else wireFrom = null;
			return true;
		}
		selectedWire = hit == null ? wireAt(mx, my) : null;
		String was = selected;
		selected = hit == null ? null : hit.id;
		if (!java.util.Objects.equals(was, selected)) rebuild = true;
		editingField = null;
		moved = false;
		if (hit != null) {
			dragNode = hit;
			beforeDrag = snapshot();
			grabX = worldX(mx) - hit.x;
			grabY = worldY(my) - hit.y;
			// In front of the others from now on.
			flow.nodes.remove(hit);
			flow.nodes.add(hit);
		} else if (selectedWire != null) {
			say("Press Delete to remove this wire.", false);
		} else {
			panning = true;
			grabX = mx - panX;
			grabY = my - panY;
		}
		return true;
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		double mx = event.x() / uiScale, my = event.y() / uiScale;
		if (Math.abs(dx) + Math.abs(dy) > 0) moved = true;
		if (dragNode != null) {
			dragNode.x = (int) Math.round(worldX(mx) - grabX);
			dragNode.y = (int) Math.round(worldY(my) - grabY);
		} else if (panning) {
			panX = (float) (mx - grabX);
			panY = (float) (my - grabY);
		} else {
			for (Widget w : widgets) w.mouseDragged(mx, my);
		}
		return true;
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		double mx = event.x() / uiScale, my = event.y() / uiScale;
		if (dragNode != null && moved) {
			// Moving a block changes nothing about what the flow does, so it keeps running.
			pushUndo(beforeDrag);
			AutoDonutConfig.save();
		} else if (dragNode != null) {
			// The settings that just opened mustn't cover the block they belong to.
			reveal(dragNode);
		}
		dragNode = null;
		panning = false;
		if (wireFrom != null && moved) {
			Flow.Node hit = nodeAt(mx, my);
			for (Flow.Node n : flow.nodes) if (n.kind != BlockKind.START && near(mx, my, n.x, n.y + NH / 2)) hit = n;
			if (hit != null && hit != wireFrom) connect(hit);
			else wireFrom = null;
		}
		for (Widget w : widgets) w.mouseReleased(mx, my);
		return true;
	}

	@Override
	public boolean mouseScrolled(double rawX, double rawY, double scrollX, double scrollY) {
		double mx = rawX / uiScale, my = rawY / uiScale;
		if (!onCanvas(mx, my)) return true;
		double wx = worldX(mx), wy = worldY(my);
		zoom = Math.max(0.5f, Math.min(1.6f, zoom * (float) Math.pow(1.12, scrollY)));
		panX = (float) (mx - LEFT - wx * zoom);
		panY = (float) (my - BAR - wy * zoom);
		return true;
	}

	private boolean anyFocused() {
		for (Widget w : widgets) if (w.isFocused()) return true;
		return false;
	}

	/** The invisible vanilla text box holds the focus while typing, so the game sends characters. */
	private void syncInputFocus() {
		boolean typing = anyFocused();
		if (typing && getFocused() != inputSink) {
			setFocused(inputSink);
			inputSink.setFocused(true);
		} else if (!typing && getFocused() == inputSink) {
			inputSink.setFocused(false);
			setFocused(null);
		}
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		int key = event.key();
		if (anyFocused()) {
			if (key == InputConstants.KEY_ESCAPE) {
				for (Widget w : widgets) w.setFocused(false);
				return true;
			}
			if (key == InputConstants.KEY_RETURN && resultsVisible()) {
				set(selected(), itemKey, results.get(0).id());
				rebuild = true;
				return true;
			}
			for (Widget w : widgets) if (w.keyPressed(event)) return true;
			return true;
		}
		boolean ctrl = (event.modifiers() & 0xA) != 0;
		if (key == InputConstants.KEY_DELETE || key == InputConstants.KEY_BACKSPACE) delete();
		else if (ctrl && key == InputConstants.KEY_Z) undo();
		else if (ctrl && key == InputConstants.KEY_D) duplicate();
		else if (key == InputConstants.KEY_ESCAPE && wireFrom != null) wireFrom = null;
		else return super.keyPressed(event);
		return true;
	}

	@Override
	public boolean charTyped(CharacterEvent event) {
		for (Widget w : widgets) if (w.charTyped(event.codepointAsString())) return true;
		return false;
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void onClose() {
		AutoDonutConfig.save();
		minecraft.gui.setScreen(AutoDonutScreen.flows(parent));
	}
}
