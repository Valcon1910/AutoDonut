package com.autodonut.client.auction;

import java.util.List;

import com.autodonut.client.config.PriceMode;

/** The price maths of the auction desk, free of any game state. */
public final class MarketPrices {
	/** What /ah showed for one item, per single item; prices are -1 when nobody else sells it. */
	public record Quote(double lowest, double middle, int listings, long at) { }

	private MarketPrices() {
	}

	/** Builds a quote from per-item prices, skipping bait listings far below the rest. */
	public static Quote quote(List<Double> perItem, long at) {
		List<Double> p = new java.util.ArrayList<>(perItem.stream().filter(v -> v > 0).sorted().toList());
		// One listing far under the others (a mistake or bait) must not drag the price down.
		while (p.size() >= 3 && p.get(0) < middle(p) * 0.4) p.remove(0);
		if (p.isEmpty()) return new Quote(-1, -1, 0, at);
		return new Quote(p.get(0), middle(p), p.size(), at);
	}

	private static double middle(List<Double> sorted) {
		int n = Math.min(5, sorted.size());
		return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
	}

	/** Total price for {@code count} items, or -1 when there is nothing to compare with. */
	public static long total(PriceMode mode, int undercutTenths, Quote quote, int count) {
		double each = mode == PriceMode.MIDDLE ? quote.middle() : quote.lowest();
		if (each <= 0) return -1;
		return Math.max(1, (long) Math.floor(each * count * (1000 - undercutTenths) / 1000.0 + 1e-6));
	}
}
