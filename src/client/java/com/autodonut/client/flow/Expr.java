package com.autodonut.client.flow;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The small maths language of flows: numbers (1.5k, 2m), names, + - * /, brackets, percentages the
 * way a calculator does them (price - 1%), and min, max, round, floor, random.
 */
public final class Expr {
	private static final Set<String> FUNCTIONS = Set.of("min", "max", "round", "floor", "random");

	private final String s;
	/** Null while only collecting names. */
	private final Map<String, Double> vars;
	private final Set<String> names = new LinkedHashSet<>();
	private int i;
	private int depth;
	/** Set when the last term was just "N%". */
	private boolean percent;

	private Expr(String s, Map<String, Double> vars) {
		this.s = s;
		this.vars = vars;
	}

	public static boolean isReserved(String name) {
		return FUNCTIONS.contains(name) || name.equalsIgnoreCase("all");
	}

	public static double eval(String s, Map<String, Double> vars) {
		double v = new Expr(s, vars).whole();
		if (Double.isNaN(v) || Double.isInfinite(v)) throw new IllegalArgumentException("can't divide by zero");
		return v;
	}

	/** The names an expression uses; throws when it isn't valid. */
	public static Set<String> names(String s) {
		Expr e = new Expr(s, null);
		e.whole();
		return e.names;
	}

	private double whole() {
		double v = sum();
		if (peek() != 0) throw new IllegalArgumentException("didn't expect \"" + peek() + "\"");
		return v;
	}

	private char peek() {
		while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
		return i < s.length() ? s.charAt(i) : 0;
	}

	private double sum() {
		if (++depth > 40) throw new IllegalArgumentException("too many brackets");
		double v = product();
		if (percent) v /= 100;
		while (peek() == '+' || peek() == '-') {
			boolean plus = s.charAt(i++) == '+';
			double r = product();
			if (percent) r = v * r / 100;
			v = plus ? v + r : v - r;
		}
		percent = false;
		depth--;
		return v;
	}

	private double product() {
		double v = unit();
		boolean p = percent;
		while (peek() == '*' || peek() == '/') {
			if (p) v /= 100;
			p = false;
			boolean times = s.charAt(i++) == '*';
			double r = unit();
			if (percent) r /= 100;
			v = times ? v * r : v / r;
		}
		percent = p;
		return v;
	}

	private double unit() {
		percent = false;
		char c = peek();
		if (c == '-') {
			i++;
			return -unit();
		}
		double v;
		if (c == '(') {
			i++;
			v = sum();
			expect(')');
		} else if (Character.isDigit(c) || c == '.') {
			int from = i;
			while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
			try {
				v = Double.parseDouble(s.substring(from, i));
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("\"" + s.substring(from, i) + "\" isn't a number");
			}
			if (i < s.length() && (i + 1 == s.length() || !Character.isLetterOrDigit(s.charAt(i + 1)))) {
				double scale = switch (Character.toLowerCase(s.charAt(i))) {
					case 'k' -> 1e3;
					case 'm' -> 1e6;
					case 'b' -> 1e9;
					default -> 0;
				};
				if (scale > 0) {
					v *= scale;
					i++;
				}
			}
		} else if (Character.isLetter(c) || c == '_') {
			int from = i;
			while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
			String name = s.substring(from, i);
			if (peek() == '(') v = call(name);
			else {
				if (isReserved(name)) throw new IllegalArgumentException("\"" + name + "\" can't be used here");
				names.add(name);
				if (vars == null) v = 1;
				else {
					Double known = vars.get(name);
					if (known == null) throw new IllegalArgumentException("\"" + name + "\" has no value yet");
					v = known;
				}
			}
		} else {
			throw new IllegalArgumentException(c == 0 ? "something is missing at the end" : "didn't expect \"" + c + "\"");
		}
		if (peek() == '%') {
			i++;
			percent = true;
		} else {
			percent = false;
		}
		return v;
	}

	private double call(String name) {
		if (!FUNCTIONS.contains(name)) throw new IllegalArgumentException("unknown function \"" + name + "\"");
		expect('(');
		double a = sum();
		if (name.equals("round") || name.equals("floor")) {
			expect(')');
			return name.equals("round") ? Math.round(a) : Math.floor(a);
		}
		expect(',');
		double b = sum();
		expect(')');
		return switch (name) {
			case "min" -> Math.min(a, b);
			case "max" -> Math.max(a, b);
			default -> Math.floor(Math.min(a, b) + Math.random() * (Math.abs(b - a) + 1));
		};
	}

	private void expect(char c) {
		if (peek() != c) throw new IllegalArgumentException("\"" + c + "\" is missing");
		i++;
	}
}
