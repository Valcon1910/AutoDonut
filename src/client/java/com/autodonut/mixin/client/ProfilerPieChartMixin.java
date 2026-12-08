package com.autodonut.mixin.client;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.debugchart.ProfilerPieChart;

/** F3+1 profiler chart: shows "Chest" instead of "minecraft:chest". */
@Mixin(ProfilerPieChart.class)
abstract class ProfilerPieChartMixin {
	private static final Pattern AUTODONUT$ID = Pattern.compile("[a-z0-9_.-]+:([a-z0-9_./-]+)");

	@ModifyArg(method = "extractRenderState",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;text(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)V"),
			index = 1)
	private String autodonut$simplify(String text) {
		if (text == null || text.indexOf(':') < 0) return text;
		Matcher m = AUTODONUT$ID.matcher(text);
		StringBuilder out = new StringBuilder();
		while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(autodonut$pretty(m.group(1))));
		m.appendTail(out);
		return out.toString();
	}

	private static String autodonut$pretty(String path) {
		String last = path.substring(path.lastIndexOf('/') + 1);
		StringBuilder b = new StringBuilder();
		for (String w : last.split("[_.]")) {
			if (w.isEmpty()) continue;
			if (b.length() > 0) b.append(' ');
			b.append(w.substring(0, 1).toUpperCase(Locale.ROOT)).append(w.substring(1));
		}
		return b.length() == 0 ? path : b.toString();
	}
}
