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
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.denkbares.semanticcore.inference.rules.PieRuleSet.Constraint;
import com.denkbares.semanticcore.inference.rules.PieRuleSet.Pattern3;
import com.denkbares.semanticcore.inference.rules.PieRuleSet.Rule;
import com.denkbares.semanticcore.inference.rules.PieRuleSet.Term;

/**
 * Forward chaining over a {@link PieRuleSet}: keeps all statements (the explicit ones and the inferred ones) in own
 * indexes and derives the closure semi-naively, every new statement is matched against each premise of each rule,
 * the other premises are joined with all statements known so far. Statements of a rule context (helper statements
 * like <tt>onto:_allTypes</tt>) are kept apart and never returned.
 * <p>
 * Removing explicit statements is incremental, with "delete and rederive" ({@link #update}): first every statement
 * that may have been derived from a removed one is deleted (also via other deleted ones; rule instances that derive a
 * statement from itself are not followed), then the deleted statements that still have a derivation from the
 * remaining ones are derived again, with everything that follows from them. If the first step would delete more than
 * half of all statements, the closure is computed anew.
 * <p>
 * Inferred statements with a literal as subject or a non-IRI as predicate are not valid RDF; like GraphDB, they are
 * not derived.
 * <p>
 * The engine keeps its own copy of each value (see {@link #canonical(Value)}): values that are equal in RDF are not
 * always equal in RDF4J, e.g. RDF4J's <tt>MemIRI</tt> is only equal to itself among the values of its factory, and a
 * factory may hold two instances of the same IRI.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public final class RuleEngine {

	private static final int VISIBLE = 0;
	private static final int DEFAULT_OVERDELETE_MINIMUM = 1000;
	private static final int DEFAULT_COMPACT_MINIMUM = 10000;

	private final PieRuleSet ruleSet;
	/** the removal falls back to inferring anew if it would delete more than half of all statements, but this many */
	private final int overdeleteMinimum;
	/** see {@link #compactIfNeeded()} */
	private final int compactMinimum;
	private final ValueFactory valueFactory = SimpleValueFactory.getInstance();

	private final Map<Value, Integer> ids = new HashMap<>();
	private final List<Value> values = new ArrayList<>();
	private final Map<Integer, Graph> graphs = new HashMap<>();
	/** the visible statements given as explicit statements */
	private final Set<Fact> explicit = new HashSet<>();
	/** the axioms of the rule set, they hold regardless of the explicit statements */
	private final Set<Fact> axiomFacts = new HashSet<>();

	private CompiledRule[] rules;
	/** per graph and constant predicate: the premises (rule index, premise index) a new statement may match */
	private Map<Integer, Map<Integer, List<int[]>>> triggers;
	/** per graph: the premises with a variable as predicate */
	private Map<Integer, List<int[]>> variableTriggers;
	/** per graph and constant predicate: the consequences (rule index, consequence index) that may derive a statement */
	private Map<Integer, Map<Integer, List<int[]>>> derivations;
	/** per graph: the consequences with a variable as predicate */
	private Map<Integer, List<int[]>> variableDerivations;
	private int[][] axioms;

	private enum Mode {
		/** complete matches derive their consequences */
		DERIVE,
		/** complete matches mark their consequences as deleted */
		OVERDELETE,
		/** a complete match only says that there is one */
		CHECK
	}

	private Mode mode = Mode.DERIVE;
	private final ArrayDeque<int[]> queue = new ArrayDeque<>();
	/** collects the new visible statements while deriving */
	private List<Fact> output;
	/** while deleting: the statements that may have lost their derivation, and the ones still to be followed */
	private Set<Fact> overdeleted;
	private ArrayDeque<int[]> deleteQueue;
	private int overdeleteLimit;
	private boolean aborted;
	/** while checking: whether a derivation was found */
	private boolean found;

	public RuleEngine(PieRuleSet ruleSet) {
		this(ruleSet, DEFAULT_OVERDELETE_MINIMUM, DEFAULT_COMPACT_MINIMUM);
	}

	/**
	 * @param overdeleteMinimum the removal falls back to inferring everything anew if it would delete more than half of
	 *                          all statements, but at least this number (default 1000)
	 * @param compactMinimum    the engine is built anew from its explicit statements if its dictionary holds more than
	 *                          three values per statement plus this number of values (default 10000)
	 */
	public RuleEngine(PieRuleSet ruleSet, int overdeleteMinimum, int compactMinimum) {
		this.ruleSet = ruleSet;
		this.overdeleteMinimum = overdeleteMinimum;
		this.compactMinimum = compactMinimum;
		clear();
	}

	public PieRuleSet getRuleSet() {
		return ruleSet;
	}

	/**
	 * The changes of the inferred statements by {@link #update}. If <tt>complete</tt> is true, the closure was
	 * computed anew: <tt>added</tt> contains all inferred statements, which replace all inferred statements known
	 * before, and <tt>removed</tt> is empty.
	 *
	 * @param added       the inferred statements to add, statements may also be inferred already
	 * @param removed     the inferred statements to remove, statements may also not be inferred (any more)
	 * @param complete    whether the closure was computed anew
	 * @param overdeleted the number of statements deleted in the first step (-1 if computed anew)
	 * @param rederived   the number of them derived again (-1 if computed anew)
	 */
	public record Update(List<Statement> added, List<Statement> removed, boolean complete, int overdeleted,
						 int rederived) {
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
		explicit.clear();
		axiomFacts.clear();
		compile();
	}

	/**
	 * Forgets all statements, takes the given explicit statements and the axioms, and returns all inferred
	 * statements, that are neither explicit nor duplicates.
	 */
	public synchronized List<Statement> load(Iterable<? extends Statement> explicitStatements) {
		clear();
		List<Fact> inferred = new ArrayList<>();
		this.output = inferred;
		try {
			for (Statement statement : explicitStatements) {
				addExplicit(statement);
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
		return toStatements(inferred);
	}

	/**
	 * Removes the given explicit statements and adds the other given ones, and returns how the inferred statements
	 * change. Removed statements that are not known as explicit statements are ignored. The removal is incremental
	 * ("delete and rederive"), unless it would delete more than half of all statements.
	 */
	public synchronized Update update(Collection<? extends Statement> removedStatements,
									  Collection<? extends Statement> addedStatements) {
		// the statements no longer explicit, and of them the ones to delete (axioms hold anyway)
		List<Fact> unmarked = new ArrayList<>();
		for (Statement statement : removedStatements) {
			Fact fact = find(statement);
			if (fact != null && explicit.remove(fact)) unmarked.add(fact);
		}
		Set<Fact> deleted = overdelete(unmarked.stream().filter(fact -> !axiomFacts.contains(fact)).toList());
		if (deleted == null) {
			// too much would be deleted, inferring everything anew is cheaper
			List<Statement> remaining = toStatements(explicit);
			remaining.addAll(addedStatements);
			return new Update(load(remaining), List.of(), true, -1, -1);
		}
		for (Fact fact : deleted) {
			graphs.get(fact.graph).remove(fact.s, fact.p, fact.o);
		}

		List<Fact> derived = new ArrayList<>();
		int rederived;
		this.output = derived;
		try {
			rederived = rederive(deleted);
			for (Statement statement : addedStatements) {
				addExplicit(statement);
			}
			run();
		}
		finally {
			this.output = null;
			queue.clear();
		}
		Update update = new Update(addedInferred(unmarked, deleted, derived), removedInferred(deleted), false,
				deleted.size(), rederived);
		compactIfNeeded();
		return update;
	}

	/**
	 * Rederive step of "delete and rederive": the deleted statements that can be derived in one step from the remaining
	 * ones are inserted again, and all that follows from them. Returns the number of deleted statements known again.
	 */
	private int rederive(Set<Fact> deleted) {
		List<Fact> seeds = new ArrayList<>();
		mode = Mode.CHECK;
		try {
			for (Fact fact : deleted) {
				if (isDerivable(fact)) seeds.add(fact);
			}
		}
		finally {
			mode = Mode.DERIVE;
		}
		for (Fact fact : seeds) {
			if (graph(fact.graph).add(fact.s, fact.p, fact.o)) {
				queue.add(fact.toArray());
				if (fact.graph == VISIBLE) output.add(fact);
			}
		}
		run();
		int rederived = 0;
		for (Fact fact : deleted) {
			if (graph(fact.graph).contains(fact.s, fact.p, fact.o)) rederived++;
		}
		return rederived;
	}

	/**
	 * The inferred statements to add to the store: the new ones (the deleted ones derived again are still in the
	 * store), and the removed explicit ones that still hold, derived again or axioms.
	 */
	private List<Statement> addedInferred(List<Fact> unmarked, Set<Fact> deleted, List<Fact> derived) {
		List<Statement> added = new ArrayList<>();
		for (Fact fact : derived) {
			if (!deleted.contains(fact)) added.add(statement(fact));
		}
		for (Fact fact : unmarked) {
			if (!explicit.contains(fact) && graph(VISIBLE).contains(fact.s, fact.p, fact.o)) added.add(statement(fact));
		}
		return added;
	}

	/**
	 * The inferred statements to remove from the store: the deleted ones not derived again.
	 */
	private List<Statement> removedInferred(Set<Fact> deleted) {
		List<Statement> removed = new ArrayList<>();
		for (Fact fact : deleted) {
			if (fact.graph == VISIBLE && !graph(VISIBLE).contains(fact.s, fact.p, fact.o)) removed.add(statement(fact));
		}
		return removed;
	}

	/**
	 * The dictionary keeps every value ever seen, also values of statements removed long ago (e.g. changed labels).
	 * If it holds much more than the statements can use, the engine is built anew from its explicit statements; the
	 * statements stay the same, so the store does not change.
	 */
	private void compactIfNeeded() {
		long total = 0;
		for (Graph graph : graphs.values()) total += graph.size;
		if (values.size() > 3 * total + compactMinimum) {
			load(toStatements(explicit));
		}
	}

	/**
	 * Whether the given statement is known as explicit statement.
	 */
	public synchronized boolean isExplicit(Statement statement) {
		Fact fact = find(statement);
		return fact != null && explicit.contains(fact);
	}

	/**
	 * The number of values in the dictionary of the engine, for diagnostics and tests.
	 */
	public synchronized int getValueCount() {
		return values.size() - 1;
	}

	/**
	 * The number of statements known, explicit and inferred, without the helper statements of rule contexts.
	 */
	public synchronized int size() {
		return graph(VISIBLE).size;
	}

	/**
	 * All statements known, explicit and inferred, without the helper statements of rule contexts.
	 */
	public synchronized Set<Statement> getStatements() {
		Set<Statement> statements = new HashSet<>();
		graph(VISIBLE).forEach((s, p, o) -> statements.add(statement(new Fact(VISIBLE, s, p, o))));
		return statements;
	}

	/**
	 * All statements known including the helper statements of the rule contexts, as text ("context subject
	 * predicate object"), to compare the complete state of two engines in tests.
	 */
	public synchronized Set<String> describeAllStatements() {
		Set<String> lines = new HashSet<>();
		graphs.forEach((graph, statements) -> statements.forEach((s, p, o) ->
				lines.add((graph == VISIBLE ? "-" : values.get(graph)) + " " + values.get(s) + " " + values.get(p) + " "
						  + values.get(o))));
		return lines;
	}

	private void compile() {
		List<Rule> ruleList = ruleSet.getRules();
		rules = new CompiledRule[ruleList.size()];
		triggers = new HashMap<>();
		variableTriggers = new HashMap<>();
		derivations = new HashMap<>();
		variableDerivations = new HashMap<>();
		for (int r = 0; r < rules.length; r++) {
			rules[r] = new CompiledRule(ruleList.get(r));
			index(rules[r].premises, r, triggers, variableTriggers);
			index(rules[r].consequences, r, derivations, variableDerivations);
		}
		List<Pattern3> axiomPatterns = ruleSet.getAxioms();
		axioms = new int[axiomPatterns.size()][];
		for (int i = 0; i < axioms.length; i++) {
			Pattern3 axiom = axiomPatterns.get(i);
			axioms[i] = new int[] { constant(axiom.subject()), constant(axiom.predicate()), constant(axiom.object()) };
			axiomFacts.add(new Fact(VISIBLE, axioms[i][0], axioms[i][1], axioms[i][2]));
		}
	}

	private static void index(int[][] patterns, int ruleIndex, Map<Integer, Map<Integer, List<int[]>>> byPredicate,
							  Map<Integer, List<int[]>> variables) {
		for (int i = 0; i < patterns.length; i++) {
			int graph = patterns[i][3];
			int predicate = patterns[i][1];
			int[] entry = { ruleIndex, i };
			if (predicate > 0) {
				byPredicate.computeIfAbsent(graph, k -> new HashMap<>())
						.computeIfAbsent(predicate, k -> new ArrayList<>())
						.add(entry);
			}
			else {
				variables.computeIfAbsent(graph, k -> new ArrayList<>()).add(entry);
			}
		}
	}

	private int constant(Term term) {
		if (term.isVariable()) throw new IllegalArgumentException("axioms must not contain variables: " + term);
		return id(valueFactory.createIRI(term.iri()));
	}

	/**
	 * A copy of the given value whose equality is the one of RDF (same text, datatype and language), independent of
	 * the implementation and the instance of the value.
	 */
	public static Value canonical(Value value) {
		ValueFactory factory = SimpleValueFactory.getInstance();
		if (value instanceof IRI iri) return factory.createIRI(iri.stringValue());
		if (value instanceof BNode bnode) return factory.createBNode(bnode.getID());
		if (value instanceof Literal literal) {
			return literal.getLanguage()
					.map(language -> factory.createLiteral(literal.getLabel(), language))
					.orElseGet(() -> factory.createLiteral(literal.getLabel(), literal.getDatatype()));
		}
		return value;
	}

	/**
	 * The given statement without context, with canonical values, see {@link #canonical(Value)}.
	 */
	public static Statement canonical(Statement statement) {
		return SimpleValueFactory.getInstance().createStatement((Resource) canonical(statement.getSubject()),
				(IRI) canonical(statement.getPredicate()), canonical(statement.getObject()));
	}

	private int id(Value value) {
		value = canonical(value);
		Integer id = ids.get(value);
		if (id == null) {
			id = values.size();
			values.add(value);
			ids.put(value, id);
		}
		return id;
	}

	/**
	 * The visible statement for the given statement, or null if one of its values is unknown.
	 */
	@Nullable
	private Fact find(Statement statement) {
		Integer s = ids.get(canonical(statement.getSubject()));
		Integer p = ids.get(canonical(statement.getPredicate()));
		Integer o = ids.get(canonical(statement.getObject()));
		return (s == null || p == null || o == null) ? null : new Fact(VISIBLE, s, p, o);
	}

	private void addExplicit(Statement statement) {
		int s = id(statement.getSubject()), p = id(statement.getPredicate()), o = id(statement.getObject());
		explicit.add(new Fact(VISIBLE, s, p, o));
		if (graph(VISIBLE).add(s, p, o)) queue.add(new int[] { VISIBLE, s, p, o });
	}

	private Graph graph(int graph) {
		return graphs.computeIfAbsent(graph, k -> new Graph());
	}

	private boolean isProtected(Fact fact) {
		return fact.graph == VISIBLE && (explicit.contains(fact) || axiomFacts.contains(fact));
	}

	private void run() {
		while (!queue.isEmpty()) {
			dispatch(queue.poll());
		}
	}

	/**
	 * Matches the given statement against every premise it may match.
	 */
	private void dispatch(int[] triple) {
		int graph = triple[0];
		Map<Integer, List<int[]>> byPredicate = triggers.get(graph);
		if (byPredicate != null) {
			List<int[]> list = byPredicate.get(triple[2]);
			if (list != null) for (int[] trigger : list) fire(trigger[0], trigger[1], triple);
		}
		List<int[]> variables = variableTriggers.get(graph);
		if (variables != null) for (int[] trigger : variables) fire(trigger[0], trigger[1], triple);
	}

	/**
	 * Delete step of "delete and rederive": collects the given removed statements and everything derivable with the
	 * help of them (also via other collected ones), based on all statements known before the removal. Explicit
	 * statements and axioms are not collected. Returns null if more than half of all statements would be collected.
	 */
	@Nullable
	private Set<Fact> overdelete(List<Fact> removed) {
		Set<Fact> deleted = new LinkedHashSet<>();
		ArrayDeque<int[]> pending = new ArrayDeque<>();
		for (Fact fact : removed) {
			if (graph(fact.graph).contains(fact.s, fact.p, fact.o) && deleted.add(fact)) pending.add(fact.toArray());
		}
		if (pending.isEmpty()) return deleted;
		int total = 0;
		for (Graph graph : graphs.values()) total += graph.size;
		overdeleted = deleted;
		deleteQueue = pending;
		overdeleteLimit = Math.max(overdeleteMinimum, total / 2);
		aborted = false;
		mode = Mode.OVERDELETE;
		try {
			while (!pending.isEmpty() && !aborted) {
				dispatch(pending.poll());
			}
			return aborted ? null : deleted;
		}
		finally {
			mode = Mode.DERIVE;
			overdeleted = null;
			deleteQueue = null;
			aborted = false;
		}
	}

	private void markDeleted(int graph, int s, int p, int o) {
		Graph statements = graphs.get(graph);
		if (statements == null || !statements.contains(s, p, o)) return;
		Fact fact = new Fact(graph, s, p, o);
		if (isProtected(fact) || !overdeleted.add(fact)) return;
		deleteQueue.add(fact.toArray());
		if (overdeleted.size() > overdeleteLimit) aborted = true;
	}

	/**
	 * Whether the given statement is one of the premises of the rule with the given binding. Such a rule instance
	 * derives the statement from itself, so it never supports the statement on its own: the last step of a shortest
	 * derivation of a statement does not use the statement itself. Deleting statements need not follow it. Example:
	 * <tt>proton_TransitiveOver</tt> with the axiom <tt>rdf:type psys:transitiveOver rdfs:subClassOf</tt> derives
	 * <tt>y rdf:type c</tt> from <tt>y rdf:type c</tt> and <tt>c rdfs:subClassOf c</tt>. Removing one
	 * <tt>c rdfs:subClassOf d</tt> deletes <tt>c rdf:type rdfs:Class</tt> (domain of <tt>rdfs:subClassOf</tt>), then
	 * <tt>c rdfs:subClassOf c</tt> (<tt>rdfs8_10</tt>), and following these instances would then delete every
	 * <tt>y rdf:type c</tt> and all that depends on it; likewise for every transitive property <tt>t</tt> via
	 * <tt>d t d</tt>, and for properties after every removed statement with the property as predicate
	 * (<tt>p rdf:type rdf:Property</tt>, <tt>p rdfs:subPropertyOf p</tt>).
	 */
	private static boolean isPremise(CompiledRule rule, int[] binding, int graph, int s, int p, int o) {
		for (int[] premise : rule.premises) {
			if (premise[3] == graph && value(premise[0], binding) == s && value(premise[1], binding) == p
				&& value(premise[2], binding) == o) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether the given statement can be derived in one step from the statements known now.
	 */
	private boolean isDerivable(Fact fact) {
		if (isProtected(fact)) return true;
		found = false;
		try {
			for (List<int[]> candidates : candidates(fact)) {
				for (int[] candidate : candidates) {
					CompiledRule rule = rules[candidate[0]];
					int[] consequence = rule.consequences[candidate[1]];
					int[] binding = new int[rule.variableCount];
					if (!bind(consequence[0], fact.s, binding) || !bind(consequence[1], fact.p, binding)
						|| !bind(consequence[2], fact.o, binding) || !rule.constraintsHold(binding)) {
						continue;
					}
					join(rule, binding, new boolean[rule.premises.length], 0);
					if (found) return true;
				}
			}
			return false;
		}
		finally {
			found = false;
		}
	}

	private List<List<int[]>> candidates(Fact fact) {
		List<List<int[]>> candidates = new ArrayList<>(2);
		Map<Integer, List<int[]>> byPredicate = derivations.get(fact.graph);
		if (byPredicate != null) {
			List<int[]> list = byPredicate.get(fact.p);
			if (list != null) candidates.add(list);
		}
		List<int[]> variables = variableDerivations.get(fact.graph);
		if (variables != null) candidates.add(variables);
		return candidates;
	}

	private boolean stopped() {
		return found || aborted;
	}

	private void fire(int ruleIndex, int premiseIndex, int[] triple) {
		CompiledRule rule = rules[ruleIndex];
		int[] binding = new int[rule.variableCount];
		int[] premise = rule.premises[premiseIndex];
		if (!bind(premise[0], triple[1], binding) || !bind(premise[1], triple[2], binding)
			|| !bind(premise[2], triple[3], binding)) {
			return;
		}
		if (!rule.constraintsHold(binding)) return;
		boolean[] used = new boolean[rule.premises.length];
		used[premiseIndex] = true;
		join(rule, binding, used, 1);
	}

	private void join(CompiledRule rule, int[] binding, boolean[] used, int matched) {
		if (stopped()) return;
		if (matched == rule.premises.length) {
			if (mode == Mode.CHECK) {
				found = true;
				return;
			}
			for (int[] consequence : rule.consequences) {
				int graph = consequence[3];
				int s = value(consequence[0], binding);
				int p = value(consequence[1], binding);
				int o = value(consequence[2], binding);
				if (mode == Mode.DERIVE) derive(graph, s, p, o);
				else if (!isPremise(rule, binding, graph, s, p, o)) markDeleted(graph, s, p, o);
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
				if (stopped()) break;
				match(rule, binding, used, matched, premise, graph, predicate, s, o);
			}
		}
		used[next] = false;
	}

	private void match(CompiledRule rule, int[] binding, boolean[] used, int matched, int[] premise, Graph graph,
					   int p, int s, int o) {
		if (s != 0) {
			IntList objects = graph.objects(p, s);
			if (objects == null) return;
			for (int i = 0; i < objects.size && !stopped(); i++) {
				int object = objects.data[i];
				if (o == 0 || o == object) step(rule, binding, used, matched, premise, s, p, object);
			}
		}
		else if (o != 0) {
			IntList subjects = graph.subjects(p, o);
			if (subjects == null) return;
			for (int i = 0; i < subjects.size && !stopped(); i++) {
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
				for (int i = 0; i < size && !stopped(); i++) {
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
			output.add(new Fact(VISIBLE, s, p, o));
		}
	}

	private Statement statement(Fact fact) {
		return valueFactory.createStatement((Resource) values.get(fact.s), (IRI) values.get(fact.p), values.get(fact.o));
	}

	@NotNull
	private List<Statement> toStatements(Collection<Fact> facts) {
		List<Statement> statements = new ArrayList<>(facts.size());
		for (Fact fact : facts) statements.add(statement(fact));
		return statements;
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
	 * A statement as ids, in the given graph (0 for the visible statements, else the id of the rule context).
	 */
	private record Fact(int graph, int s, int p, int o) {
		private int[] toArray() {
			return new int[] { graph, s, p, o };
		}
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
			return new int[] { term(pattern.subject(), variables), term(pattern.predicate(), variables),
					term(pattern.object(), variables), graph };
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

	private interface TripleConsumer {
		void accept(int s, int p, int o);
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

		private boolean remove(int s, int p, int o) {
			Map<Integer, IntList> bySubject = pso.get(p);
			if (bySubject == null) return false;
			IntList objects = bySubject.get(s);
			if (objects == null || !objects.remove(o)) return false;
			if (objects.size == 0) bySubject.remove(s);
			if (bySubject.isEmpty()) pso.remove(p);
			Map<Integer, IntList> byObject = pos.get(p);
			IntList subjects = byObject.get(o);
			subjects.remove(s);
			if (subjects.size == 0) byObject.remove(o);
			if (byObject.isEmpty()) pos.remove(p);
			int[] count = counts.get(p);
			if (--count[0] == 0) counts.remove(p);
			size--;
			return true;
		}

		private boolean contains(int s, int p, int o) {
			IntList objects = objects(p, s);
			return objects != null && objects.contains(o);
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

		private void forEach(TripleConsumer consumer) {
			pso.forEach((p, bySubject) -> bySubject.forEach((s, objects) -> {
				for (int i = 0; i < objects.size; i++) consumer.accept(s, p, objects.data[i]);
			}));
		}
	}

	/**
	 * The values in the order they were added (removing moves the last one into the gap). Long lists (e.g. a
	 * transitive property of the root of a hierarchy) get a map of the positions of their values, for lookups and
	 * removals; lists only appended to and never asked for a value (the index by object) get it only when a value is
	 * removed.
	 */
	private static final class IntList {
		private static final int INDEX_THRESHOLD = 32;

		private int[] data = new int[2];
		private int size = 0;
		private Map<Integer, Integer> positions = null;

		private boolean contains(int value) {
			if (positions != null) return positions.containsKey(value);
			for (int i = 0; i < size; i++) {
				if (data[i] == value) return true;
			}
			return false;
		}

		/** adds without creating the map of positions, for lists that are never asked for a value */
		private void append(int value) {
			if (size == data.length) data = Arrays.copyOf(data, size * 2);
			data[size++] = value;
			if (positions != null) positions.put(value, size - 1);
		}

		private void add(int value) {
			append(value);
			if (positions == null && size > INDEX_THRESHOLD) index();
		}

		private boolean remove(int value) {
			if (positions == null && size > INDEX_THRESHOLD) index();
			int index = -1;
			if (positions != null) {
				Integer position = positions.remove(value);
				if (position != null) index = position;
			}
			else {
				for (int i = 0; i < size; i++) {
					if (data[i] == value) {
						index = i;
						break;
					}
				}
			}
			if (index < 0) return false;
			int last = data[--size];
			if (index != size) {
				data[index] = last;
				if (positions != null) positions.put(last, index);
			}
			return true;
		}

		private void index() {
			positions = new HashMap<>(size * 2);
			for (int i = 0; i < size; i++) positions.put(data[i], i);
		}
	}
}
