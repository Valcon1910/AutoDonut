package com.autodonut.client.flow;

import static com.autodonut.client.flow.BlockKind.*;

/** Ready-made flows to start from; the player only picks the chests. */
public final class FlowSamples {
	private FlowSamples() {
	}

	/** 0 = just a Start block, 1 = craft and sell at a profit, 2 = store items. */
	public static Flow create(int kind) {
		Flow f = new Flow();
		if (kind == 1) craftAndSell(f);
		else if (kind == 2) store(f);
		else add(f, START, 20, 60);
		return f;
	}

	private static Flow.Node add(Flow f, BlockKind kind, int x, int y) {
		Flow.Node n = new Flow.Node(kind, x, y);
		f.nodes.add(n);
		return n;
	}

	private static void join(Flow f, Flow.Node a, int port, Flow.Node b) {
		f.wires.add(new Flow.Wire(a.id, port, b.id));
	}

	private static void craftAndSell(Flow f) {
		f.name = "Craft and sell";
		String apple = "minecraft:golden_apple";
		Flow.Node start = add(f, START, 0, 70).with("every", "20");
		Flow.Node gold = add(f, TAKE, 138, 10).with("item", "minecraft:gold_ingot").with("amount", "128");
		Flow.Node fruit = add(f, TAKE, 138, 130).with("item", "minecraft:apple").with("amount", "16");
		Flow.Node craft = add(f, CRAFT, 276, 70).with("item", apple).with("amount", "16");
		Flow.Node market = add(f, MARKET, 414, 70).with("item", apple);
		Flow.Node check = add(f, IF, 552, 70).with("a", "price").with("b", "870");
		Flow.Node list = add(f, LIST, 690, 10).with("item", apple).with("amount", "16").with("price", "price - 1%").with("floor", "860");
		Flow.Node shelf = add(f, STORE, 690, 130).with("item", apple);
		join(f, start, 0, gold);
		join(f, start, 0, fruit);
		join(f, gold, 0, craft);
		join(f, fruit, 0, craft);
		join(f, craft, 0, market);
		join(f, market, 0, check);
		join(f, check, 0, list);
		join(f, check, 1, shelf);
	}

	private static void store(Flow f) {
		f.name = "Store items";
		Flow.Node start = add(f, START, 0, 60).with("every", "5");
		Flow.Node store = add(f, STORE, 150, 60);
		join(f, start, 0, store);
	}
}
