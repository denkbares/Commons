/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 *
 * This is free software; you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option) any
 * later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this software; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA, or see the FSF
 * site: http://www.fsf.org.
 */

package com.denkbares.semanticcore.inference.rules;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * A rule set in the .pie format of GraphDB: prefixes, axioms and rules with premises, constraints and consequences,
 * as for example <tt>builtin_Rules-horst-optimized-with-property-chains.pie</tt>. Supported is what the OWL-Horst rule
 * sets use: IRIs (abbreviated with a prefix or complete) and variables as terms, <tt>[Constraint x != y, ...]</tt>,
 * <tt>[Context &lt;iri&gt;]</tt> for helper statements in an own context, and <tt>[Cut]</tt>, which is only a hint
 * for GraphDB and ignored here. Literals as terms and consistency checks are not supported.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public final class PieRuleSet {

	private static final Map<String, PieRuleSet> resourceCache = new ConcurrentHashMap<>();
	private static final Pattern TERM = Pattern.compile("<[^>]*>|[A-Za-z_][A-Za-z0-9_]*");
	private static final Pattern ANNOTATION = Pattern.compile("\\[\\s*(Constraint|Context|Cut)([^]]*)]");

	private final List<Pattern3> axioms;
	private final List<Rule> rules;

	private PieRuleSet(List<Pattern3> axioms, List<Rule> rules) {
		this.axioms = Collections.unmodifiableList(axioms);
		this.rules = Collections.unmodifiableList(rules);
	}

	/**
	 * The axioms: patterns with constant terms only.
	 */
	public List<Pattern3> getAxioms() {
		return axioms;
	}

	public List<Rule> getRules() {
		return rules;
	}

	/**
	 * Returns the rule set of the given class path resource, parsed only once.
	 */
	@NotNull
	public static PieRuleSet fromResource(String resource) {
		return resourceCache.computeIfAbsent(resource, name -> {
			try (InputStream stream = PieRuleSet.class.getResourceAsStream(name)) {
				if (stream == null) throw new IllegalArgumentException("rule set not found: " + name);
				return parse(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
			}
			catch (IOException e) {
				throw new IllegalStateException("cannot read rule set " + name, e);
			}
		});
	}

	@NotNull
	public static PieRuleSet parse(String text) {
		Map<String, String> prefixes = new LinkedHashMap<>();
		List<Pattern3> axioms = new ArrayList<>();
		List<Rule> rules = new ArrayList<>();
		String section = null;
		RuleBuilder rule = null;
		for (String rawLine : text.split("\\R")) {
			String line = stripComment(rawLine).trim();
			if (line.isEmpty()) continue;
			if (section == null) {
				if (line.startsWith("Prefices")) section = "Prefices";
				else if (line.startsWith("Axioms")) section = "Axioms";
				else if (line.startsWith("Rules")) section = "Rules";
				else throw new IllegalArgumentException("unexpected line outside of a section: " + line);
				continue;
			}
			if (line.equals("{")) continue;
			if (line.equals("}")) {
				if (rule != null) rules.add(rule.build());
				rule = null;
				section = null;
				continue;
			}
			switch (section) {
				case "Prefices" -> {
					int colon = line.indexOf(':');
					if (colon < 0) throw new IllegalArgumentException("invalid prefix: " + line);
					prefixes.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
				}
				case "Axioms" -> axioms.add(parsePattern(line, prefixes, null).pattern);
				case "Rules" -> {
					if (line.startsWith("Id:")) {
						if (rule != null) rules.add(rule.build());
						rule = new RuleBuilder(line.substring(3).trim());
					}
					else if (line.matches("-{3,}")) {
						if (rule == null) throw new IllegalArgumentException("separator outside of a rule");
						rule.inConsequences = true;
					}
					else {
						if (rule == null) throw new IllegalArgumentException("pattern outside of a rule: " + line);
						ParsedLine parsed = parsePattern(line, prefixes, rule);
						if (rule.inConsequences) rule.consequences.add(parsed.pattern);
						else rule.premises.add(parsed.pattern);
					}
				}
				default -> throw new IllegalStateException(section);
			}
		}
		if (rule != null) rules.add(rule.build());
		return new PieRuleSet(axioms, rules);
	}

	/**
	 * Removes a line comment: "//" at the start of the line or after white space, but not inside an IRI or in the
	 * "http://" of a prefix.
	 */
	private static String stripComment(String line) {
		boolean inIri = false;
		for (int i = 0; i < line.length() - 1; i++) {
			char c = line.charAt(i);
			if (c == '<') inIri = true;
			else if (c == '>') inIri = false;
			else if (!inIri && c == '/' && line.charAt(i + 1) == '/'
					 && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
				return line.substring(0, i);
			}
		}
		return line;
	}

	private record ParsedLine(Pattern3 pattern) {
	}

	private static ParsedLine parsePattern(String line, Map<String, String> prefixes, @Nullable RuleBuilder rule) {
		int annotationStart = line.indexOf('[');
		String triple = annotationStart < 0 ? line : line.substring(0, annotationStart);
		Matcher matcher = TERM.matcher(triple);
		List<Term> terms = new ArrayList<>(3);
		while (matcher.find()) terms.add(toTerm(matcher.group(), prefixes));
		if (terms.size() != 3) throw new IllegalArgumentException("expected three terms: " + line);
		String context = null;
		if (annotationStart >= 0) {
			Matcher annotations = ANNOTATION.matcher(line.substring(annotationStart));
			while (annotations.find()) {
				String kind = annotations.group(1);
				String content = annotations.group(2).trim();
				if (kind.equals("Context")) {
					context = toTerm(content, prefixes).iri();
				}
				else if (kind.equals("Constraint")) {
					if (rule == null) throw new IllegalArgumentException("constraint outside of a rule: " + line);
					for (String constraint : content.split(",")) {
						String[] sides = constraint.split("!=");
						if (sides.length != 2) throw new IllegalArgumentException("unsupported constraint: " + constraint);
						rule.constraints.add(new Constraint(toTerm(sides[0].trim(), prefixes), toTerm(sides[1].trim(), prefixes)));
					}
				}
			}
		}
		return new ParsedLine(new Pattern3(terms.get(0), terms.get(1), terms.get(2), context));
	}

	private static Term toTerm(String token, Map<String, String> prefixes) {
		if (token.startsWith("<")) {
			String content = token.substring(1, token.length() - 1);
			int colon = content.indexOf(':');
			if (colon > 0) {
				String prefix = prefixes.get(content.substring(0, colon));
				if (prefix != null) return Term.iri(prefix + content.substring(colon + 1));
			}
			return Term.iri(content);
		}
		if (!token.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("unsupported term: " + token);
		return Term.variable(token);
	}

	/**
	 * A term of a pattern: either an IRI or a variable.
	 */
	public record Term(@Nullable String iri, @Nullable String variable) {
		static Term iri(String iri) {
			return new Term(iri, null);
		}

		static Term variable(String name) {
			return new Term(null, name);
		}

		public boolean isVariable() {
			return variable != null;
		}

		@Override
		public String toString() {
			return isVariable() ? variable : "<" + iri + ">";
		}
	}

	/**
	 * A statement pattern, optionally restricted to statements of the given (helper) context.
	 */
	public record Pattern3(Term subject, Term predicate, Term object, @Nullable String context) {
		@Override
		public String toString() {
			return subject + " " + predicate + " " + object + (context == null ? "" : " [Context <" + context + ">]");
		}
	}

	/**
	 * The two terms must not be equal.
	 */
	public record Constraint(Term left, Term right) {
	}

	public record Rule(String id, List<Pattern3> premises, List<Constraint> constraints, List<Pattern3> consequences) {
	}

	private static final class RuleBuilder {
		private final String id;
		private final List<Pattern3> premises = new ArrayList<>();
		private final List<Constraint> constraints = new ArrayList<>();
		private final List<Pattern3> consequences = new ArrayList<>();
		private boolean inConsequences = false;

		private RuleBuilder(String id) {
			this.id = id;
		}

		private Rule build() {
			if (premises.isEmpty() || consequences.isEmpty()) {
				throw new IllegalArgumentException("rule " + id + " needs premises and consequences");
			}
			return new Rule(id, List.copyOf(premises), List.copyOf(constraints), List.copyOf(consequences));
		}
	}
}
