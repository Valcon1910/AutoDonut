package com.autodonut.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.gui.render.pip.GuiProfilerChartRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.gui.pip.GuiProfilerChartRenderState;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.util.profiling.ResultField;

/** Draws the F3+1 profiler chart as a 3D donut (a ring with a hole) instead of a pie. */
@Mixin(GuiProfilerChartRenderer.class)
abstract class GuiProfilerChartRendererMixin {
	private static final float OUTER = 105f, INNER = 52f, DEPTH = 10f;

	@Inject(method = "renderToTexture(Lnet/minecraft/client/renderer/state/gui/pip/GuiProfilerChartRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V",
			at = @At("HEAD"), cancellable = true)
	private void autodonut$donut(GuiProfilerChartRenderState state, PoseStack pose, SubmitNodeCollector out, CallbackInfo ci) {
		ci.cancel();
		pose.translate(0f, -5f, 0f);
		// Pass 1: the side walls (outer front and the hole's back), then the top face over them.
		double start = 0;
		for (ResultField f : state.chartData()) {
			double s = start, pct = f.percentage;
			int side = ARGB.multiply(ARGB.opaque(f.getColor()), -8355712);
			out.submitCustomGeometry(pose, RenderTypes.debugQuads(), (p, v) -> {
				walls(p, v, s, pct, INNER, false, side);
				walls(p, v, s, pct, OUTER, true, side);
			});
			start += pct;
		}
		start = 0;
		for (ResultField f : state.chartData()) {
			double s = start, pct = f.percentage;
			int top = ARGB.opaque(f.getColor());
			out.submitCustomGeometry(pose, RenderTypes.debugQuads(), (p, v) -> {
				int n = Mth.floor(pct / 4.0) + 1;
				for (int i = 0; i < n; i++) {
					float a0 = angle(s + pct * i / n), a1 = angle(s + pct * (i + 1) / n);
					quad(p, v, x(a0, OUTER), y(a0, OUTER), x(a1, OUTER), y(a1, OUTER),
							x(a1, INNER), y(a1, INNER), x(a0, INNER), y(a0, INNER), top);
				}
			});
			start += pct;
		}
	}

	private static void walls(PoseStack.Pose p, VertexConsumer v, double s, double pct, float r, boolean front, int color) {
		int n = Mth.floor(pct / 4.0) + 1;
		for (int i = 0; i < n; i++) {
			float a0 = angle(s + pct * i / n), a1 = angle(s + pct * (i + 1) / n);
			float y0 = y(a0, r), y1 = y(a1, r);
			if (((y0 + y1) / 2f >= 0f) != front) continue;
			quad(p, v, x(a0, r), y0, x(a0, r), y0 + DEPTH, x(a1, r), y1 + DEPTH, x(a1, r), y1, color);
		}
	}

	private static float angle(double pct) { return (float) (pct * Math.PI * 2 / 100.0); }
	private static float x(float a, float r) { return Mth.sin(a) * r; }
	private static float y(float a, float r) { return Mth.cos(a) * r * 0.5f; }

	/** Both windings, so face culling never hides a side. */
	private static void quad(PoseStack.Pose p, VertexConsumer v, float x0, float y0, float x1, float y1,
			float x2, float y2, float x3, float y3, int c) {
		v.addVertex(p, x0, y0, 0f).setColor(c); v.addVertex(p, x1, y1, 0f).setColor(c);
		v.addVertex(p, x2, y2, 0f).setColor(c); v.addVertex(p, x3, y3, 0f).setColor(c);
		v.addVertex(p, x3, y3, 0f).setColor(c); v.addVertex(p, x2, y2, 0f).setColor(c);
		v.addVertex(p, x1, y1, 0f).setColor(c); v.addVertex(p, x0, y0, 0f).setColor(c);
	}
}
