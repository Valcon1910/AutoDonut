package com.autodonut.client.flow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A user-made automation: blocks joined by wires. Saved with the settings. */
public final class Flow {
	/** One block: its kind, its place on the canvas and what the player filled in. */
	public static final class Node {
		public String id = newId();
		public BlockKind kind;
		public int x, y;
		public Map<String, String> p = new LinkedHashMap<>();

		public Node() {
		}

		public Node(BlockKind kind, int x, int y) {
			this.kind = kind;
			this.x = x;
			this.y = y;
			for (BlockKind.Field f : kind.fields) p.put(f.key(), f.initial());
		}

		public Node with(String key, String value) {
			p.put(key, value);
			return this;
		}

		public String get(String key) {
			String v = p.get(key);
			return v == null ? "" : v.trim();
		}
	}

	/** From an output of one block (an If has two: 0 = yes, 1 = no) to the input of another. */
	public static final class Wire {
		public String from;
		public int port;
		public String to;

		public Wire() {
		}

		public Wire(String from, int port, String to) {
			this.from = from;
			this.port = port;
			this.to = to;
		}
	}

	public String id = newId();
	public String name = "New flow";
	public boolean enabled;
	public List<Node> nodes = new ArrayList<>();
	public List<Wire> wires = new ArrayList<>();

	static String newId() {
		return UUID.randomUUID().toString().substring(0, 8);
	}

	public Node node(String nodeId) {
		for (Node n : nodes) if (n.id.equals(nodeId)) return n;
		return null;
	}

	public Node start() {
		for (Node n : nodes) if (n.kind == BlockKind.START) return n;
		return null;
	}

	/** Minutes between runs, or 0 when it only runs by hand. */
	public double everyMinutes() {
		Node s = start();
		if (s == null || s.get("every").isEmpty()) return 0;
		try {
			return Math.max(0, Expr.eval(s.get("every"), Map.of()));
		} catch (IllegalArgumentException e) {
			return 0;
		}
	}

	/** Whether {@code to} can be reached from {@code from} along the wires. */
	public boolean leadsTo(String from, String to) {
		Set<String> seen = new HashSet<>();
		List<String> open = new ArrayList<>(List.of(from));
		while (!open.isEmpty()) {
			String at = open.remove(open.size() - 1);
			if (at.equals(to)) return true;
			if (!seen.add(at)) continue;
			for (Wire w : wires) if (w.from.equals(at)) open.add(w.to);
		}
		return false;
	}

	/** Connects two blocks, or removes that wire if it is there. Returns why it can't, or null. */
	public String toggleWire(String from, int port, String to) {
		if (wires.removeIf(w -> w.from.equals(from) && w.port == port && w.to.equals(to))) return null;
		Node target = node(to);
		if (target == null || target.kind == BlockKind.START) return "Start has no input.";
		if (leadsTo(to, from)) return "That would make a loop. Use \"Repeat every\" on the Start block instead.";
		wires.add(new Wire(from, port, to));
		return null;
	}

	public void remove(Node n) {
		nodes.remove(n);
		wires.removeIf(w -> w.from.equals(n.id) || w.to.equals(n.id));
	}

	/** Drops anything a hand-edited or newer settings file could contain that would break. */
	public void sanitize() {
		if (id == null) id = newId();
		if (name == null) name = "Flow";
		if (nodes == null) nodes = new ArrayList<>();
		if (wires == null) wires = new ArrayList<>();
		nodes.removeIf(n -> n == null || n.kind == null || n.id == null);
		for (Node n : nodes) if (n.p == null) n.p = new LinkedHashMap<>();
		List<Wire> all = new ArrayList<>(wires);
		wires.clear();
		for (Wire w : all) {
			if (w == null || w.from == null || w.to == null || node(w.from) == null || node(w.to) == null) continue;
			if (!leadsTo(w.to, w.from) && node(w.to).kind != BlockKind.START) wires.add(w);
		}
	}

	/** What stops this block from running, or null when it's ready. */
	public String problem(Node n) {
		for (BlockKind.Field f : n.kind.fields) {
			String v = n.get(f.key());
			switch (f.type()) {
				case ITEM -> {
					if (v.isEmpty()) return "Choose an item";
					if (com.autodonut.client.auction.ItemIndex.byId(v) == null) return "Unknown item";
				}
				case BLOCK -> {
					if (Spot.parse(v) == null) return n.kind == BlockKind.CRAFT ? "Choose a crafting table" : "Choose a chest";
				}
				case NAME -> {
					if (!v.matches("[A-Za-z_][A-Za-z0-9_]*")) return "Give the result a name";
					if (Expr.isReserved(v)) return "\"" + v + "\" can't be used as a name";
				}
				case NUMBER, AMOUNT -> {
					if (v.isEmpty() || (f.type() == BlockKind.Type.AMOUNT && v.equalsIgnoreCase("all"))) {
						if (v.isEmpty() && !f.optional()) return "Fill in \"" + f.label() + "\"";
						continue;
					}
					try {
						for (String name : Expr.names(v)) {
							if (!definedBefore(n, name)) return "No block before this gives \"" + name + "\"";
						}
					} catch (IllegalArgumentException e) {
						return f.label() + ": " + e.getMessage();
					}
				}
				case TEXT -> {
					if (v.isEmpty()) return "Fill in \"" + f.label() + "\"";
				}
				case CHOICE -> { }
			}
		}
		return null;
	}

	private boolean definedBefore(Node n, String name) {
		for (Node o : nodes) {
			if (o != n && name.equals(o.get("name")) && leadsTo(o.id, n.id)) return true;
		}
		return false;
	}

	/** What stops the whole flow from starting, or null. Blocks not joined to Start don't run. */
	public String problem() {
		Node start = start();
		if (start == null) return "Add a Start block";
		boolean any = false;
		for (Node n : nodes) {
			if (!leadsTo(start.id, n.id)) continue;
			if (n != start) any = true;
			String p = problem(n);
			if (p != null) return n.kind.title + ": " + p;
		}
		return any ? null : "Connect a block to Start";
	}
}
