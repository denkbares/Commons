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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;

import com.denkbares.semanticcore.inference.rules.PieRuleSet.Constraint;
import com.denkbares.semanticcore.inference.rules.PieRuleSet.Pattern3;
import com.denkbares.semanticcore.inference.rules.PieRuleSet.Rule;
import com.denkbares.semanticcore.inference.rules.PieRuleSet.Term;

/**
 * Forward chaining over a {@link PieRuleSet}: keeps all statements (the explicit ones and the inferred ones) in own
 * indexes and derives the closure semi-naively, every new statement is matched against each premise of each rule,
 * the other premises are joined with all statements known so far. Statements of a rule context (helper statements
 * like <tt>onto:_allTypes</tt>) are kept apart and never returned. Removing statements is not supported
 * incrementally; the closure is computed anew with {@link #load(Iterable)}.
 * <p>
 * Inferred statements with a literal as subject or a non-IRI as predicate are not valid RDF; like GraphDB, they are
 * not derived.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public final class RuleEngine {

	private static final int VISIBLE = 0;

	private final PieRuleSet ruleSet;
	private final ValueFactory valueFactory = SimpleValueFactory.getInstance();

	private final Map<Value, Integer> ids = new HashMap<>();
	private final List<Value> values = new ArrayList<>();
	private final Map<Integer, Graph> graphs = new HashMap<>();

	private CompiledRule[] rules;
	/** per graph and constant predicate: the premises (rule index, premise index) a new statement may match */
	private Map<Integer, Map<Integer, List<int[]>>> triggers;
	/** per graph: the premises with a variable as predicate */
	private Map<Integer, List<int[]>> variableTriggers;
	private int[][] axioms;

	private final ArrayDeque<int[]> queue = new ArrayDeque<>();
	private List<Statement> output;

	public RuleEngine(PieRuleSet ruleSet) {
		this.ruleSet = ruleSet;
		clear();
	}

	/**
	 * Forgets all statements.
	 */
	public synchronized void clear() {
		ids.clear();
		values.clear();
		values.add(null); // id 0 means "unbound"
		graphs.clear();
		graphs.put(VISIBLE, new Graph());
		compile();
	}

	/**
	 * Forgets all statements, takes the given explicit statements and the axioms, and returns all inferred
	 * statements, that are neither explicit nor duplicates.
	 */
	public synchronized List<Statement> load(Iterable<? extends Statement> explicitStatements) {
		clear();
		List<Statement> inferred = new ArrayList<>();
		this.output = inferred;
		try {
			for (Statement statement : explicitStatements) {
				int[] triple = { VISIBLE, id(statement.getSubject()), id(statement.getPredicate()), id(statement.getObject()) };
				if (graph(VISIBLE).add(triple[1], triple[2], triple[3])) queue.add(triple);
			}
			for (int[] axiom : axioms) {
				derive(VISIBLE, axiom[0], axiom[1], axiom[2]);
			}
			run();
		}
		finally {
			this.output = null;
			queue.clear();
		}
		return inferred;
	}

	/**
	 * Takes the given explicit statements in addition and returns the statements that are inferred from them, that
	 * were neither known nor inferred before.
	 */
	public synchronized List<Statement> add(Iterable<? extends Statement> explicitStatements) {
		List<Statement> inferred = new ArrayList<>();
		this.output = inferred;
		try {
			for (Statement statement : explicitStatements) {
				int[] triple = { VISIBLE, id(statement.getSubject()), id(statement.getPredicate()), id(statement.getObject()) };
				if (graph(VISIBLE).add(triple[1], triple[2], triple[3])) queue.add(triple);
			}
			run();
		}
		finally {
			this.output = null;
			queue.clear();
		}
		return inferred;
	}

	/**
	 * The number of statements known, explicit and inferred, without the helper statements of rule contexts.
	 */
	public synchronized int size() {
		return graph(VISIBLE).size;
	}

	private void compile() {
		List<Rule> ruleList = ruleSet.getRules();
		rules = new CompiledRule[ruleList.size()];
		triggers = new HashMap<>();
		variableTriggers = new HashMap<>();
		for (int r = 0; r < rules.length; r++) {
			rules[r] = new CompiledRule(ruleList.get(r));
			int[][] premises = rules[r].premises;
			for (int p = 0; p < premises.length; p++) {
				int graph = premises[p][3];
				int predicate = premises[p][1];
				int[] trigger = { r, p };
				if (predicate > 0) {
					triggers.computeIfAbsent(graph, k -> new HashMap<>()).computeIfAbsent(predicate, k -> new ArrayList<>()).add(trigger);
				}
				else {
					variableTriggers.computeIfAbsent(graph, k -> new ArrayList<>()).add(trigger);
				}
			}
		}
		List<Pattern3> axiomPatterns = ruleSet.getAxioms();
		axioms = new int[axiomPatterns.size()][];
		for (int i = 0; i < axioms.length; i++) {
			Pattern3 axiom = axiomPatterns.get(i);
			axioms[i] = new int[] { constant(axiom.subject()), constant(axiom.predicate()), constant(axiom.object()) };
		}
	}

	private int constant(Term term) {
		if (term.isVariable()) throw new IllegalArgumentException("axioms must not contain variables: " + term);
		return id(valueFactory.createIRI(term.iri()));
	}

	private int id(Value value) {
		Integer id = ids.get(value);
		if (id == null) {
			id = values.size();
			values.add(value);
			ids.put(value, id);
		}
		return id;
	}

	private Graph graph(int graph) {
		return graphs.computeIfAbsent(graph, k -> new Graph());
	}

	private void run() {
		while (!queue.isEmpty()) {
			int[] triple = queue.poll();
			int graph = triple[0];
			Map<Integer, List<int[]>> byPredicate = triggers.get(graph);
			if (byPredicate != null) {
				List<int[]> list = byPredicate.get(triple[2]);
				if (list != null) for (int[] trigger : list) fire(trigger[0], trigger[1], triple);
			}
			List<int[]> variables = variableTriggers.get(graph);
			if (variables != null) for (int[] trigger : variables) fire(trigger[0], trigger[1], triple);
		}
	}

	private void fire(int ruleIndex, int premiseIndex, int[] triple) {
		CompiledRule rule = rules[ruleIndex];
		int[] binding = new int[rule.variableCount];
		int[] premise = rule.premises[premiseIndex];
		if (!bind(premise[0], triple[1], binding) || !bind(premise[1], triple[2], binding) || !bind(premise[2], triple[3], binding)) {
			return;
		}
		if (!rule.constraintsHold(binding)) return;
		boolean[] used = new boolean[rule.premises.length];
		used[premiseIndex] = true;
		join(rule, binding, used, 1);
	}

	private void join(CompiledRule rule, int[] binding, boolean[] used, int matched) {
		if (matched == rule.premises.length) {
			for (int[] consequence : rule.consequences) {
				derive(consequence[3], value(consequence[0], binding), value(consequence[1], binding), value(consequence[2], binding));
			}
			return;
		}
		// join the premise with the fewest candidates next
		int next = -1;
		long best = Long.MAX_VALUE;
		for (int i = 0; i < rule.premises.length; i++) {
			if (used[i]) continue;
			long estimate = estimate(rule.premises[i], binding);
			if (estimate < best) {
				best = estimate;
				next = i;
			}
		}
		if (best == 0) return;
		int[] premise = rule.premises[next];
		Graph graph = graphs.get(premise[3]);
		if (graph == null) return;
		used[next] = true;
		int s = value(premise[0], binding), p = value(premise[1], binding), o = value(premise[2], binding);
		if (p != 0) {
			match(rule, binding, used, matched, premise, graph, p, s, o);
		}
		else {
			for (Integer predicate : new ArrayList<>(graph.pso.keySet())) {
				match(rule, binding, used, matched, premise, graph, predicate, s, o);
			}
		}
		used[next] = false;
	}

	private void match(CompiledRule rule, int[] binding, boolean[] used, int matched, int[] premise, Graph graph, int p, int s, int o) {
		if (s != 0) {
			IntList objects = graph.objects(p, s);
			if (objects == null) return;
			for (int i = 0; i < objects.size; i++) {
				int object = objects.data[i];
				if (o == 0 || o == object) step(rule, binding, used, matched, premise, s, p, object);
			}
		}
		else if (o != 0) {
			IntList subjects = graph.subjects(p, o);
			if (subjects == null) return;
			for (int i = 0; i < subjects.size; i++) {
				step(rule, binding, used, matched, premise, subjects.data[i], p, o);
			}
		}
		else {
			Map<Integer, IntList> bySubject = graph.pso.get(p);
			if (bySubject == null) return;
			// copy, the rules may add statements of this predicate while we iterate
			for (Map.Entry<Integer, IntList> entry : new ArrayList<>(bySubject.entrySet())) {
				IntList objects = entry.getValue();
				int size = objects.size;
				for (int i = 0; i < size; i++) {
					step(rule, binding, used, matched, premise, entry.getKey(), p, objects.data[i]);
				}
			}
		}
	}

	private void step(CompiledRule rule, int[] binding, boolean[] used, int matched, int[] premise, int s, int p, int o) {
		int[] saved = binding.clone();
		if (bind(premise[0], s, binding) && bind(premise[1], p, binding) && bind(premise[2], o, binding)
			&& rule.constraintsHold(binding)) {
			join(rule, binding, used, matched + 1);
		}
		System.arraycopy(saved, 0, binding, 0, binding.length);
	}

	private long estimate(int[] premise, int[] binding) {
		Graph graph = graphs.get(premise[3]);
		if (graph == null) return 0;
		int s = value(premise[0], binding), p = value(premise[1], binding), o = value(premise[2], binding);
		if (p == 0) return Long.MAX_VALUE - 1;
		if (s != 0) {
			IntList objects = graph.objects(p, s);
			return objects == null ? 0 : objects.size;
		}
		if (o != 0) {
			IntList subjects = graph.subjects(p, o);
			return subjects == null ? 0 : subjects.size;
		}
		return graph.count(p);
	}

	private void derive(int graph, int s, int p, int o) {
		if (graph == VISIBLE) {
			// no literal as subject, only IRIs as predicate: such statements are not valid RDF
			if (!(values.get(s) instanceof Resource) || !(values.get(p) instanceof IRI)) return;
		}
		if (!graph(graph).add(s, p, o)) return;
		queue.add(new int[] { graph, s, p, o });
		if (graph == VISIBLE && output != null) {
			output.add(valueFactory.createStatement((Resource) values.get(s), (IRI) values.get(p), values.get(o)));
		}
	}

	private static int value(int term, int[] binding) {
		return term > 0 ? term : binding[-term - 1];
	}

	private static boolean bind(int term, int value, int[] binding) {
		if (term > 0) return term == value;
		int index = -term - 1;
		if (binding[index] == 0) {
			binding[index] = value;
			return true;
		}
		return binding[index] == value;
	}

	/**
	 * A rule with its terms as ids: constants are positive ids, variables are -(index + 1).
	 */
	private final class CompiledRule {
		private final int variableCount;
		private final int[][] premises;
		private final int[][] constraints;
		private final int[][] consequences;

		private CompiledRule(Rule rule) {
			Map<String, Integer> variables = new HashMap<>();
			premises = rule.premises().stream().map(pattern -> compile(pattern, variables)).toArray(int[][]::new);
			consequences = rule.consequences().stream().map(pattern -> compile(pattern, variables)).toArray(int[][]::new);
			constraints = new int[rule.constraints().size()][];
			for (int i = 0; i < constraints.length; i++) {
				Constraint constraint = rule.constraints().get(i);
				constraints[i] = new int[] { term(constraint.left(), variables), term(constraint.right(), variables) };
			}
			variableCount = variables.size();
		}

		private int[] compile(Pattern3 pattern, Map<String, Integer> variables) {
			int graph = pattern.context() == null ? VISIBLE : id(valueFactory.createIRI(pattern.context()));
			return new int[] { term(pattern.subject(), variables), term(pattern.predicate(), variables), term(pattern.object(), variables), graph };
		}

		private int term(Term term, Map<String, Integer> variables) {
			if (term.isVariable()) {
				return -(variables.computeIfAbsent(term.variable(), k -> variables.size()) + 1);
			}
			return id(valueFactory.createIRI(term.iri()));
		}

		/** a constraint holds as long as one of its sides is unbound */
		private boolean constraintsHold(int[] binding) {
			for (int[] constraint : constraints) {
				int left = value(constraint[0], binding), right = value(constraint[1], binding);
				if (left != 0 && left == right) return false;
			}
			return true;
		}
	}

	/**
	 * The statements of one context, indexed by predicate and subject and by predicate and object.
	 */
	private static final class Graph {
		private final Map<Integer, Map<Integer, IntList>> pso = new HashMap<>();
		private final Map<Integer, Map<Integer, IntList>> pos = new HashMap<>();
		private final Map<Integer, int[]> counts = new HashMap<>();
		private int size = 0;

		private boolean add(int s, int p, int o) {
			IntList objects = pso.computeIfAbsent(p, k -> new HashMap<>()).computeIfAbsent(s, k -> new IntList());
			if (objects.contains(o)) return false;
			objects.add(o);
			pos.computeIfAbsent(p, k -> new HashMap<>()).computeIfAbsent(o, k -> new IntList()).append(s);
			counts.computeIfAbsent(p, k -> new int[1])[0]++;
			size++;
			return true;
		}

		private IntList objects(int p, int s) {
			Map<Integer, IntList> bySubject = pso.get(p);
			return bySubject == null ? null : bySubject.get(s);
		}

		private IntList subjects(int p, int o) {
			Map<Integer, IntList> byObject = pos.get(p);
			return byObject == null ? null : byObject.get(o);
		}

		private long count(int p) {
			int[] count = counts.get(p);
			return count == null ? 0 : count[0];
		}
	}

	/**
	 * The values in the order they were added; long lists (e.g. a transitive property of the root of a hierarchy)
	 * get a hash set for the lookup.
	 */
	private static final class IntList {
		private static final int HASH_THRESHOLD = 32;

		private int[] data = new int[2];
		private int size = 0;
		private java.util.Set<Integer> lookup = null;

		private boolean contains(int value) {
			if (lookup != null) return lookup.contains(value);
			for (int i = 0; i < size; i++) {
				if (data[i] == value) return true;
			}
			return false;
		}

		/** adds without maintaining the lookup, for lists that are never asked for a value */
		private void append(int value) {
			if (size == data.length) data = Arrays.copyOf(data, size * 2);
			data[size++] = value;
		}

		private void add(int value) {
			append(value);
			if (lookup != null) {
				lookup.add(value);
			}
			else if (size > HASH_THRESHOLD) {
				lookup = new java.util.HashSet<>(size * 2);
				for (int i = 0; i < size; i++) lookup.add(data[i]);
			}
		}
	}
}
