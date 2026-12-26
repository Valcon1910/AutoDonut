package com.autodonut.client.config;

/** Where an Auto Auction price comes from. */
public enum PriceMode {
	/** The typed price. */
	FIXED("Fixed"),
	/** The lowest listing on /ah, plus or minus a percentage. */
	LOWEST("Lowest"),
	/** The middle of the five cheapest listings, plus or minus a percentage. */
	MIDDLE("Middle of 5");

	private final String label;

	PriceMode(String label) {
		this.label = label;
	}

	public String label() {
		return label;
	}
}
