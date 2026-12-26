package com.autodonut.client.ui.widget;

import java.util.List;
import java.util.function.Consumer;

import com.autodonut.client.config.AutoDonutConfig;
import com.autodonut.client.flow.BlockKind;
import com.autodonut.client.flow.Flow;
import com.autodonut.client.flow.FlowRunner;
import com.autodonut.client.ui.Anim;
import com.autodonut.client.ui.Ui;
import com.autodonut.client.ui.UiSounds;

/** The player's flows: name, how it's doing, edit, delete and an on/off switch. */
public class FlowList extends Widget {
	private static final int ROW = 40, GAP = 5;
	private final List<Flow> flows;
	private final Consumer<Flow> edit;
	private final java.util.Map<String, ToggleSwitch> switches = new java.util.HashMap<>();
	private int scroll;
	/** The flow whose Delete was pressed once and needs a second press. */
	private String confirming;
	private String problemFor, problem;

	public FlowList(List<Flow> flows, Consumer<Flow> edit) {
		this.flows = flows;
		this.edit = edit;
	}

	@Override
	protected boolean hoverSound() {
		return false;
	}

	private int maxScroll() {
		return Math.max(0, flows.size() * (ROW + GAP) - GAP - h);
	}

	private int rowY(int i) {
		return y + i * (ROW + GAP) - scroll;
	}

	@Override
	protected void draw(Ui ui, int mx, int my) {
		var t = ui.theme;
		if (flows.isEmpty()) {
			ui.card(x, y, w, 74, 4, t.surface(), t.border());
			ui.bold("No flows yet", x + 12, y + 12, t.text());
			int ly = y + 28;
			for (String line : ui.wrap("A flow does a chain of steps for you: take gold and apples from a chest, craft golden apples, check the price on /ah and sell them only at a profit. Start empty, or from one of the examples above.", w - 24)) {
				ui.text(line, x + 12, ly, t.textMuted());
				ly += 11;
			}
			return;
		}
		scroll = Math.max(0, Math.min(maxScroll(), scroll));
		ui.scissor(x, y, x + w, y + h);
		for (int i = 0; i < flows.size(); i++) {
			Flow f = flows.get(i);
			int ry = rowY(i);
			if (ry + ROW < y || ry > y + h) continue;
			boolean over = contains(mx, my) && my >= ry && my < ry + ROW;
			ui.card(x, ry, w, ROW, 4, over ? t.surfaceHover() : t.surface(), FlowRunner.get().isRunning(f) ? t.accent() : t.border());
			ui.text(ui.trim(f.name, w - 150), x + 10, ry + 7, t.text());
			// The blocks in small: a strip of their colours.
			int dx = x + 10 + ui.width(ui.trim(f.name, w - 150)) + 8;
			for (Flow.Node n : f.nodes) {
				if (n.kind == BlockKind.START || dx > x + w - 118) continue;
				ui.round(dx, ry + 8, 6, 6, 2, n.kind.color);
				dx += 8;
			}
			FlowRunner.Note note = FlowRunner.get().note(f);
			String text = f.id.equals(problemFor) ? problem : note != null ? note.text() : f.everyMinutes() > 0 ? "Off. Runs every " + f.nodes.stream()
					.filter(n -> n.kind == BlockKind.START).findFirst().map(n -> n.get("every")).orElse("") + " min when on" : "Off. Runs once when turned on";
			int tone = f.id.equals(problemFor) ? 2 : note == null ? 0 : note.tone();
			ui.text(ui.trim(text, w - 130), x + 10, ry + 23, tone == 2 ? Ui.WARNING : tone == 0 ? t.textMuted() : t.success());
			button(ui, "Edit", editX(), ry, 34, mx, my, t.text());
			boolean sure = f.id.equals(confirming);
			button(ui, sure ? "Sure?" : "Delete", editX() + 38, ry, 40, mx, my, sure ? t.danger() : t.textMuted());
			ToggleSwitch s = switches.computeIfAbsent(f.id, k -> new ToggleSwitch(() -> f.enabled, on -> { }));
			s.bounds(x + w - 10 - ToggleSwitch.WIDTH, ry + 13, ToggleSwitch.WIDTH, ToggleSwitch.HEIGHT);
			s.render(ui, mx, my);
		}
		ui.endScissor();
	}

	private int editX() {
		return x + w - 10 - ToggleSwitch.WIDTH - 8 - 78;
	}

	private void button(Ui ui, String label, int bx, int ry, int bw, int mx, int my, int color) {
		boolean over = mx >= bx && mx < bx + bw && my >= ry + 12 && my < ry + 28;
		ui.card(bx, ry + 12, bw, 16, 3, over ? ui.theme.track() : ui.theme.panel(), ui.theme.border());
		ui.textCentered(label, bx + bw / 2, ry + 16, over ? Anim.lerpColor(color, ui.theme.text(), 0.4f) : color);
	}

	@Override
	public boolean mouseClicked(double mx, double my) {
		if (!contains(mx, my)) return false;
		for (int i = 0; i < flows.size(); i++) {
			int ry = rowY(i);
			if (my < ry || my >= ry + ROW) continue;
			Flow f = flows.get(i);
			UiSounds.click();
			String was = confirming;
			confirming = null;
			problemFor = null;
			if (mx >= x + w - 14 - ToggleSwitch.WIDTH) {
				problem = FlowRunner.get().setEnabled(f, !f.enabled);
				if (problem != null) problemFor = f.id;
			} else if (mx >= editX() + 38 && mx < editX() + 78) {
				if (f.id.equals(was)) {
					FlowRunner.get().forget(f);
					flows.remove(f);
					AutoDonutConfig.save();
				} else {
					confirming = f.id;
				}
			} else {
				edit.accept(f);
			}
			return true;
		}
		return true;
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double amount) {
		if (!contains(mx, my)) return false;
		scroll = Math.max(0, Math.min(maxScroll(), scroll - (int) Math.round(amount * 22)));
		return true;
	}
}
