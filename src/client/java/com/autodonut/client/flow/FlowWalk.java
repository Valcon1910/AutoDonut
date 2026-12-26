package com.autodonut.client.flow;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;

import com.autodonut.client.auction.ItemIndex;
import com.autodonut.client.auction.MarketWatch;
import com.autodonut.client.config.PriceFormat;

/** Walks a flow from Start: which block is next, given the branches taken so far. */
public final class FlowWalk {
	private final Flow flow;
	private final List<Flow.Node> order = new ArrayList<>();
	private final Set<String> reached = new HashSet<>();
	/** Wires taken so far. */
	public final Set<Flow.Wire> taken = new HashSet<>();
	public final Map<String, Double> vars = new HashMap<>();
	private int at = -1;

	public FlowWalk(Flow flow) {
		this.flow = flow;
		// Every block comes after all blocks leading to it; side by side ones run top to bottom.
		List<Flow.Node> left = new ArrayList<>(flow.nodes);
		left.sort(Comparator.<Flow.Node>comparingInt(n -> n.y).thenComparingInt(n -> n.x));
		while (!left.isEmpty()) {
			Flow.Node next = null;
			for (Flow.Node n : left) {
				if (flow.wires.stream().noneMatch(w -> w.to.equals(n.id) && left.contains(flow.node(w.from)))) {
					next = n;
					break;
				}
			}
			if (next == null) break;
			left.remove(next);
			order.add(next);
		}
		Flow.Node start = flow.start();
		if (start != null) reached.add(start.id);
	}

	/** The next block to run, or null at the end. */
	public Flow.Node next() {
		while (++at < order.size()) {
			if (reached.contains(order.get(at).id)) return order.get(at);
		}
		return null;
	}

	/** Goes on along the wires of this output. */
	public void leave(Flow.Node n, int port) {
		for (Flow.Wire w : flow.wires) {
			if (w.from.equals(n.id) && w.port == port) {
				reached.add(w.to);
				taken.add(w);
			}
		}
	}

	public double number(Flow.Node n, String key, double empty) {
		String v = n.get(key);
		return v.isEmpty() ? empty : Expr.eval(v, vars);
	}

	/** An amount; "all" (or nothing) is Integer.MAX_VALUE. */
	public int amount(Flow.Node n) {
		String v = n.get("amount");
		if (v.isEmpty() || v.equalsIgnoreCase("all")) return Integer.MAX_VALUE;
		return (int) Math.max(0, Math.min(1_000_000, Math.floor(Expr.eval(v, vars) + 1e-6)));
	}

	public boolean compare(Flow.Node n) {
		double a = number(n, "a", 0), b = number(n, "b", 0);
		return switch (n.get("op")) {
			case "<=" -> a <= b + 1e-6;
			case "=" -> Math.abs(a - b) < 1e-6;
			case "!=" -> Math.abs(a - b) >= 1e-6;
			default -> a >= b - 1e-6;
		};
	}

	/** Puts the values of names into a message: "Price is {price}". */
	public String fill(String text) {
		for (var e : vars.entrySet()) text = text.replace("{" + e.getKey() + "}", show(e.getValue()));
		return text;
	}

	public static String show(double v) {
		if (Math.abs(v) >= 10_000) return PriceFormat.format(Math.round(v));
		return v == Math.rint(v) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.2f", v);
	}

	/** One step of a test run: the block, the wires lit so far and what would happen. */
	public record Step(String node, Set<Flow.Wire> wires, String text) { }

	/** Walks the flow without doing anything. Counts and chests are assumed to have what's asked. */
	public static List<Step> test(Flow flow) {
		List<Step> steps = new ArrayList<>();
		FlowWalk walk = new FlowWalk(flow);
		Flow.Node n;
		while ((n = walk.next()) != null) {
			int port = 0;
			String text;
			try {
				String item = BlockKind.item(n);
				switch (n.kind) {
					case START -> text = flow.everyMinutes() > 0 ? "Starts every " + show(flow.everyMinutes()) + " minutes." : "Starts when you turn it on.";
					case TAKE -> text = "Take " + amountText(walk, n) + " " + item + " from the chest.";
					case STORE -> text = "Put " + amountText(walk, n) + " " + item + " in the chest.";
					case CRAFT -> text = "Craft " + amountText(walk, n) + " " + item + ".";
					case COUNT -> {
						walk.vars.put(n.get("name"), 64.0);
						text = "Count " + item + ". This test assumes 64.";
					}
					case MARKET -> {
						var e = ItemIndex.byId(n.get("item"));
						var q = MarketWatch.get().peek(e.stack());
						double v = q == null ? 1000 : Math.max(0, n.get("from").equals("Middle") ? q.middle() : q.lowest());
						walk.vars.put(n.get("name"), v);
						text = q == null ? "Look up " + item + " on /ah. This test assumes $1,000 each." : item + " sells for $" + show(v) + " each.";
					}
					case MATH -> {
						double v = walk.number(n, "value", 0);
						walk.vars.put(n.get("name"), v);
						text = n.get("name") + " is " + show(v) + ".";
					}
					case IF -> {
						boolean yes = walk.compare(n);
						port = yes ? 0 : 1;
						text = show(walk.number(n, "a", 0)) + " " + n.get("op") + " " + show(walk.number(n, "b", 0)) + ": " + (yes ? "yes." : "no.");
					}
					case LIST -> {
						double price = walk.number(n, "price", 0), floor = walk.number(n, "floor", 0);
						text = price < floor ? "$" + show(price) + " each is below $" + show(floor) + ", so it isn't listed."
								: "List " + amountText(walk, n) + " " + item + " for $" + show(price) + " each.";
					}
					case WAIT -> text = "Wait " + show(walk.number(n, "seconds", 0)) + " seconds.";
					case TELL -> text = "Tell you: " + walk.fill(n.get("text"));
					default -> text = "";
				}
			} catch (IllegalArgumentException e) {
				steps.add(new Step(n.id, Set.copyOf(walk.taken), "Stops here: " + e.getMessage() + "."));
				return steps;
			}
			steps.add(new Step(n.id, Set.copyOf(walk.taken), text));
			walk.leave(n, port);
		}
		return steps;
	}

	private static String amountText(FlowWalk walk, Flow.Node n) {
		int a = walk.amount(n);
		return a == Integer.MAX_VALUE ? "all" : Integer.toString(a);
	}
}
