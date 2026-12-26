package com.autodonut.client.ui;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.CraftingTableBlock;

import com.autodonut.client.AutoDonutClient;
import com.autodonut.client.config.AutoDonutConfig;
import com.autodonut.client.flow.BlockKind;
import com.autodonut.client.flow.Flow;
import com.autodonut.client.flow.Spot;

/** "Choose a chest": closes the editor until the player right-clicks the block, then opens it again. */
public final class FlowPicker {
	private static final Ui UI = new Ui();
	private static Flow flow;
	private static Flow.Node node;
	private static Screen parent;
	private static boolean done;
	private static String hint = "";

	private FlowPicker() {
	}

	public static void begin(Flow f, Flow.Node n, Screen back) {
		flow = f;
		node = n;
		parent = back;
		done = false;
		hint = "";
		Minecraft.getInstance().gui.setScreen(null);
	}

	public static boolean active() {
		return node != null;
	}

	public static void register() {
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
			if (node == null || !level.isClientSide()) return InteractionResult.PASS;
			if (!done) pick(level, hit.getBlockPos());
			// The click only chooses the block: the server never sees it.
			return InteractionResult.FAIL;
		});
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			if (node == null) return;
			if (mc.player == null) {
				node = null;
				return;
			}
			// Escape (or any other menu) goes back to the editor without choosing.
			if (done || mc.gui.screen() != null) {
				Flow f = flow;
				Flow.Node n = node;
				node = null;
				mc.gui.setScreen(new FlowScreen(f, parent).select(n));
			}
		});
		HudElementRegistry.addLast(AutoDonutClient.id("flow_pick"), FlowPicker::extract);
	}

	private static void pick(Level level, BlockPos pos) {
		var state = level.getBlockState(pos);
		boolean table = state.getBlock() instanceof CraftingTableBlock;
		boolean wantTable = node.kind == BlockKind.CRAFT;
		if (wantTable != table || (!table && !(level.getBlockEntity(pos) instanceof net.minecraft.world.Container)
				&& !(state.getBlock() instanceof net.minecraft.world.level.block.EnderChestBlock))) {
			hint = wantTable ? "That isn't a crafting table" : "That isn't a chest";
			UiSounds.hover();
			return;
		}
		node.p.put("at", Spot.of(level, pos).save());
		com.autodonut.client.flow.FlowRunner.get().edited(flow);
		AutoDonutConfig.save();
		UiSounds.click();
		done = true;
	}

	private static void extract(GuiGraphicsExtractor g, DeltaTracker delta) {
		if (node == null) return;
		Minecraft mc = Minecraft.getInstance();
		UI.g = g;
		UI.font = mc.font;
		UI.theme = Theme.current(AutoDonutConfig.get());
		UI.alpha = 1;
		String text = hint.isEmpty() ? "Right-click the " + (node.kind == BlockKind.CRAFT ? "crafting table" : "chest") + " to use. Esc goes back." : hint;
		int w = UI.width(text) + 20, x = (g.guiWidth() - w) / 2, y = 24;
		UI.card(x, y, w, 20, 5, UI.theme.panel(), node.kind.color);
		UI.text(text, x + 10, y + 6, hint.isEmpty() ? UI.theme.text() : Ui.WARNING);
	}
}
