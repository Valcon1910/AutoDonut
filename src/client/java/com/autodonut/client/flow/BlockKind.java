package com.autodonut.client.flow;

import java.util.List;

/** The kinds of block a flow is built from, with the settings each one has. */
public enum BlockKind {
	START("Start", "Start", 0xFF4FD68D, "Runs the blocks after it.",
			f(Type.NUMBER, "every", "Repeat every (minutes)", "by hand", "")),
	TAKE("Take from chest", "Items", 0xFFFFD36B, "Takes items out of a chest you can reach.",
			f(Type.BLOCK, "at", "Chest", "", ""), f(Type.ITEM, "item", "Item", "", ""),
			f(Type.AMOUNT, "amount", "How many", "all", "all"), f(Type.NUMBER, "keep", "Leave in the chest", "0", "")),
	STORE("Put in chest", "Items", 0xFFFFD36B, "Puts items from your inventory in a chest.",
			f(Type.BLOCK, "at", "Chest", "", ""), f(Type.ITEM, "item", "Item", "", ""),
			f(Type.AMOUNT, "amount", "How many", "all", "all"), f(Type.NUMBER, "keep", "Keep on you", "0", "")),
	CRAFT("Craft", "Items", 0xFF8FD0FF, "Crafts at a table, with a recipe you have unlocked.",
			f(Type.BLOCK, "at", "Crafting table", "", ""), f(Type.ITEM, "item", "Item to make", "", ""),
			f(Type.AMOUNT, "amount", "How many", "all", "all")),
	COUNT("Count items", "Items", 0xFF8FD0FF, "Counts an item in your inventory.",
			f(Type.ITEM, "item", "Item", "", ""), f(Type.NAME, "name", "Call the result", "count", "count")),
	MARKET("Read market", "Auction", 0xFFC7A6FF, "Looks up what one item sells for on /ah.",
			f(Type.ITEM, "item", "Item", "", ""),
			new Field(Type.CHOICE, "from", "Price from", "", "Lowest", List.of("Lowest", "Middle"), false),
			f(Type.NAME, "name", "Call the result", "price", "price")),
	LIST("List on /ah", "Auction", 0xFFEE6EA6, "Sells one stack on the auction house.",
			f(Type.ITEM, "item", "Item", "", ""), new Field(Type.AMOUNT, "amount", "How many (up to a stack)", "all", "all", List.of(), true),
			new Field(Type.NUMBER, "price", "Price for each one", "price - 1%", "", List.of(), false),
			f(Type.NUMBER, "floor", "Never below (each)", "no limit", "")),
	MATH("Maths", "Logic", 0xFFC7A6FF, "Works something out and gives it a name.",
			new Field(Type.NUMBER, "value", "Work out", "price * 64 - 5%", "", List.of(), false),
			f(Type.NAME, "name", "Call the result", "total", "result")),
	IF("If", "Logic", 0xFFFFA36B, "Goes on along Yes or No.",
			new Field(Type.NUMBER, "a", "This", "price", "", List.of(), false),
			new Field(Type.CHOICE, "op", "Is", "", ">=", List.of(">=", "<=", "=", "!="), false),
			new Field(Type.NUMBER, "b", "That", "1.5k", "", List.of(), false)),
	WAIT("Wait", "Logic", 0xFFC9CED8, "Waits, then goes on.",
			new Field(Type.NUMBER, "seconds", "Seconds", "random(20, 40)", "30", List.of(), false)),
	TELL("Tell me", "Logic", 0xFF4FD68D, "Shows you a chat message only you can see.",
			f(Type.TEXT, "text", "Message", "Price is {price}", ""));

	public enum Type { ITEM, BLOCK, AMOUNT, NUMBER, NAME, CHOICE, TEXT }

	/** One setting of a block. */
	public record Field(Type type, String key, String label, String hint, String initial, List<String> options, boolean optional) { }

	public final String title;
	public final String group;
	public final int color;
	public final String about;
	public final List<Field> fields;

	BlockKind(String title, String group, int color, String about, Field... fields) {
		this.title = title;
		this.group = group;
		this.color = color;
		this.about = about;
		this.fields = List.of(fields);
	}

	private static Field f(Type type, String key, String label, String hint, String initial) {
		return new Field(type, key, label, hint, initial, List.of(), true);
	}

	public int outputs() {
		return this == IF ? 2 : 1;
	}

	/** The two lines shown on a block. */
	public String[] lines(Flow.Node n) {
		return switch (this) {
			case START -> new String[] { n.get("every").isEmpty() ? "By hand" : "Every " + n.get("every") + " min", "" };
			case TAKE, STORE -> new String[] { amount(n) + " " + item(n), spot(n, "No chest yet") };
			case CRAFT -> new String[] { amount(n) + " " + item(n), spot(n, "No table yet") };
			case COUNT -> new String[] { item(n), n.get("name") + " = count" };
			case MARKET -> new String[] { item(n), n.get("name") + " = " + n.get("from").toLowerCase(java.util.Locale.ROOT) };
			case LIST -> new String[] { amount(n) + " " + item(n), "for " + dash(n.get("price")) + " each" };
			case MATH -> new String[] { n.get("name") + " =", dash(n.get("value")) };
			case IF -> new String[] { dash(n.get("a")) + " " + n.get("op"), dash(n.get("b")) };
			case WAIT -> new String[] { dash(n.get("seconds")) + " seconds", "" };
			case TELL -> new String[] { dash(n.get("text")), "" };
		};
	}

	private static String dash(String s) {
		return s.isEmpty() ? "..." : s;
	}

	private static String amount(Flow.Node n) {
		return n.get("amount").isEmpty() ? "all" : n.get("amount");
	}

	static String item(Flow.Node n) {
		var e = com.autodonut.client.auction.ItemIndex.byId(n.get("item"));
		return e == null ? "No item yet" : e.name();
	}

	private static String spot(Flow.Node n, String none) {
		Spot s = Spot.parse(n.get("at"));
		return s == null ? none : s.label();
	}
}
