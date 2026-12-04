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

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.stream.Stream;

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
 * <p>
 * The engine holds all statements of a store a second time, so its indexes are kept small: ids instead of values,
 * open addressing tables of ints instead of boxed hash maps, and the one value most keys have is kept in the table
 * itself (see {@link Index}).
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

	/** replaced (not cleared) when the engine forgets all statements, see {@link StatementList} */
	private Dictionary values = new Dictionary();
	private final Map<Integer, Graph> graphs = new HashMap<>();
	/** the visible statements given as explicit statements */
	private final TripleSet explicit = new TripleSet();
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
	private final IntQueue queue = new IntQueue();
	/** collects the new visible statements while deriving */
	private Triples output;
	/** while deleting: the statements that may have lost their derivation, and the ones still to be followed */
	private Set<Fact> overdeleted;
	private IntQueue deleteQueue;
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
		// new instances: statement lists returned before keep reading the values they were created with
		values = new Dictionary();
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
		Triples inferred = new Triples();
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
		return statements(inferred);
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
			if (fact != null && explicit.remove(fact.s, fact.p, fact.o)) unmarked.add(fact);
		}
		Set<Fact> deleted = overdelete(unmarked.stream().filter(fact -> !axiomFacts.contains(fact)).toList());
		if (deleted == null) {
			// too much would be deleted, inferring everything anew is cheaper
			List<Statement> remaining = explicitStatements();
			return new Update(load(() -> Stream.concat(remaining.stream(), addedStatements.stream()).iterator()),
					List.of(), true, -1, -1);
		}
		for (Fact fact : deleted) {
			graphs.get(fact.graph).remove(fact.s, fact.p, fact.o);
		}
		for (Graph graph : graphs.values()) {
			graph.dropRemovalPositions();
		}

		Triples derived = new Triples();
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
				queue.add(fact.graph, fact.s, fact.p, fact.o);
				if (fact.graph == VISIBLE) output.add(fact.s, fact.p, fact.o);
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
	private List<Statement> addedInferred(List<Fact> unmarked, Set<Fact> deleted, Triples derived) {
		List<Statement> added = new ArrayList<>();
		for (int i = 0; i < derived.size; i++) {
			Fact fact = derived.get(i);
			if (!deleted.contains(fact)) added.add(statement(fact));
		}
		for (Fact fact : unmarked) {
			if (!explicit.contains(fact.s, fact.p, fact.o) && graph(VISIBLE).contains(fact.s, fact.p, fact.o)) {
				added.add(statement(fact));
			}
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
			load(explicitStatements());
		}
	}

	/**
	 * Whether the given statement is known as explicit statement.
	 */
	public synchronized boolean isExplicit(Statement statement) {
		Fact fact = find(statement);
		return fact != null && explicit.contains(fact.s, fact.p, fact.o);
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
		return values.add(canonical(value));
	}

	/**
	 * The visible statement for the given statement, or null if one of its values is unknown.
	 */
	@Nullable
	private Fact find(Statement statement) {
		int s = values.id(canonical(statement.getSubject()));
		int p = values.id(canonical(statement.getPredicate()));
		int o = values.id(canonical(statement.getObject()));
		return (s == 0 || p == 0 || o == 0) ? null : new Fact(VISIBLE, s, p, o);
	}

	private void addExplicit(Statement statement) {
		int s = id(statement.getSubject()), p = id(statement.getPredicate()), o = id(statement.getObject());
		explicit.add(s, p, o);
		if (graph(VISIBLE).add(s, p, o)) queue.add(VISIBLE, s, p, o);
	}

	private Graph graph(int graph) {
		return graphs.computeIfAbsent(graph, k -> new Graph());
	}

	private boolean isProtected(Fact fact) {
		return fact.graph == VISIBLE && (explicit.contains(fact.s, fact.p, fact.o) || axiomFacts.contains(fact));
	}

	private void run() {
		int[] triple = new int[4];
		while (queue.poll(triple)) {
			dispatch(triple);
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
		IntQueue pending = new IntQueue();
		for (Fact fact : removed) {
			if (graph(fact.graph).contains(fact.s, fact.p, fact.o) && deleted.add(fact)) {
				pending.add(fact.graph, fact.s, fact.p, fact.o);
			}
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
			int[] triple = new int[4];
			while (!aborted && pending.poll(triple)) {
				dispatch(triple);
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
		deleteQueue.add(graph, s, p, o);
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
			for (Integer predicate : new ArrayList<>(graph.predicates())) {
				if (stopped()) break;
				match(rule, binding, used, matched, premise, graph, predicate, s, o);
			}
		}
		used[next] = false;
	}

	private void match(CompiledRule rule, int[] binding, boolean[] used, int matched, int[] premise, Graph graph,
					   int p, int s, int o) {
		// while matching, statements are only added: a list only grows, and a table that grows is replaced by a new one
		// (the one read here stays as it is); statements added while iterating need not be visited, they are queued
		if (s != 0) {
			Index bySubject = graph.pso.get(p);
			if (bySubject == null) return;
			if (o != 0) {
				if (bySubject.contains(s, o)) step(rule, binding, used, matched, premise, s, p, o);
				return;
			}
			int entry = bySubject.lookup(s);
			if (entry > 0) {
				step(rule, binding, used, matched, premise, s, p, entry);
			}
			else if (entry < 0) {
				IntList objects = bySubject.list(entry);
				for (int i = 0; i < objects.size && !stopped(); i++) {
					step(rule, binding, used, matched, premise, s, p, objects.data[i]);
				}
			}
		}
		else if (o != 0) {
			Index byObject = graph.pos.get(p);
			if (byObject == null) return;
			int entry = byObject.lookup(o);
			if (entry > 0) {
				step(rule, binding, used, matched, premise, entry, p, o);
			}
			else if (entry < 0) {
				IntList subjects = byObject.list(entry);
				for (int i = 0; i < subjects.size && !stopped(); i++) {
					step(rule, binding, used, matched, premise, subjects.data[i], p, o);
				}
			}
		}
		else {
			Index bySubject = graph.pso.get(p);
			if (bySubject == null) return;
			int[] keys = bySubject.entries.keys;
			int[] entries = bySubject.entries.values;
			for (int slot = 0; slot < keys.length && !stopped(); slot++) {
				int subject = keys[slot];
				if (subject == 0) continue;
				int entry = entries[slot];
				if (entry > 0) {
					step(rule, binding, used, matched, premise, subject, p, entry);
				}
				else {
					IntList objects = bySubject.list(entry);
					int size = objects.size;
					for (int i = 0; i < size && !stopped(); i++) {
						step(rule, binding, used, matched, premise, subject, p, objects.data[i]);
					}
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
			Index bySubject = graph.pso.get(p);
			return bySubject == null ? 0 : bySubject.count(s);
		}
		if (o != 0) {
			Index byObject = graph.pos.get(p);
			return byObject == null ? 0 : byObject.count(o);
		}
		return graph.count(p);
	}

	private void derive(int graph, int s, int p, int o) {
		if (graph == VISIBLE) {
			// no literal as subject, only IRIs as predicate: such statements are not valid RDF
			if (!(values.get(s) instanceof Resource) || !(values.get(p) instanceof IRI)) return;
		}
		if (!graph(graph).add(s, p, o)) return;
		queue.add(graph, s, p, o);
		if (graph == VISIBLE && output != null) {
			output.add(s, p, o);
		}
	}

	private Statement statement(Fact fact) {
		return valueFactory.createStatement((Resource) values.get(fact.s), (IRI) values.get(fact.p), values.get(fact.o));
	}

	/**
	 * The statements of the given triples, created when they are read, see {@link StatementList}.
	 */
	@NotNull
	private List<Statement> statements(Triples triples) {
		return new StatementList(triples, values, valueFactory);
	}

	/**
	 * The explicit statements, created when they are read; the list stays valid when the engine forgets all
	 * statements.
	 */
	@NotNull
	private List<Statement> explicitStatements() {
		Triples triples = new Triples();
		explicit.forEach(triples::add);
		return statements(triples);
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

	private interface PairConsumer {
		void accept(int key, int value);
	}

	/**
	 * Statements of one context, indexed by predicate and subject.
	 */
	private static class TripleSet {
		protected final Map<Integer, Index> pso = new HashMap<>();
		protected int size = 0;

		protected boolean add(int s, int p, int o) {
			if (!pso.computeIfAbsent(p, k -> new Index()).add(s, o, true)) return false;
			size++;
			return true;
		}

		protected boolean remove(int s, int p, int o) {
			Index bySubject = pso.get(p);
			if (bySubject == null || !bySubject.remove(s, o)) return false;
			if (bySubject.isEmpty()) pso.remove(p);
			size--;
			return true;
		}

		protected boolean contains(int s, int p, int o) {
			Index bySubject = pso.get(p);
			return bySubject != null && bySubject.contains(s, o);
		}

		protected void forEach(TripleConsumer consumer) {
			pso.forEach((p, bySubject) -> bySubject.forEach((s, o) -> consumer.accept(s, p, o)));
		}

		protected void clear() {
			pso.clear();
			size = 0;
		}
	}

	/**
	 * The statements of one context, indexed by predicate and subject and by predicate and object.
	 */
	private static final class Graph extends TripleSet {
		private final Map<Integer, Index> pos = new HashMap<>();
		/** lists of the index by object that got a map of positions for removing, see {@link #dropRemovalPositions()} */
		private List<IntList> removalPositions = new ArrayList<>();

		@Override
		protected boolean add(int s, int p, int o) {
			if (!super.add(s, p, o)) return false;
			// no check needed, the index by subject knows the statement is new
			pos.computeIfAbsent(p, k -> new Index(removalPositions)).add(o, s, false);
			return true;
		}

		@Override
		protected boolean remove(int s, int p, int o) {
			if (!super.remove(s, p, o)) return false;
			Index byObject = pos.get(p);
			byObject.remove(o, s);
			if (byObject.isEmpty()) pos.remove(p);
			return true;
		}

		@Override
		protected void clear() {
			super.clear();
			pos.clear();
		}

		/**
		 * The lists of the index by object are never asked for a value, a map of their positions is only needed while
		 * removing statements; it would take several times the memory of the list itself.
		 */
		private void dropRemovalPositions() {
			if (removalPositions.isEmpty()) return;
			for (IntList list : removalPositions) list.positions = null;
			removalPositions = new ArrayList<>();
			for (Index index : pos.values()) index.removalPositions = removalPositions;
		}

		private long count(int p) {
			Index bySubject = pso.get(p);
			return bySubject == null ? 0 : bySubject.valueCount;
		}

		private Set<Integer> predicates() {
			return pso.keySet();
		}
	}

	/**
	 * The values of keys, e.g. the objects of the subjects of one predicate. Ids are positive, so the entry of a key in
	 * the table tells its values: the value itself, if the key has only one (most keys), or -(index + 1) of the list of
	 * its values. A key without values has no entry (0).
	 */
	private static final class Index {
		private final IntIntMap entries = new IntIntMap(4);
		/** if not null, lists that get a map of their positions for removing are collected here */
		private List<IntList> removalPositions;
		private IntList[] lists = null;
		private int listsUsed = 0;
		/** indexes of free places in lists, used before lists grows */
		private int[] free = null;
		private int freeCount = 0;
		private long valueCount = 0;

		private Index() {
			this(null);
		}

		private Index(List<IntList> removalPositions) {
			this.removalPositions = removalPositions;
		}

		/** the entry of the given key: 0 if it has no values, the value if it has only one, else the list */
		private int lookup(int key) {
			return entries.get(key);
		}

		private IntList list(int entry) {
			return lists[-entry - 1];
		}

		private int count(int key) {
			int entry = lookup(key);
			return entry > 0 ? 1 : entry < 0 ? list(entry).size : 0;
		}

		private boolean contains(int key, int value) {
			int entry = lookup(key);
			return entry > 0 ? entry == value : entry < 0 && list(entry).contains(value);
		}

		private boolean isEmpty() {
			return entries.size == 0;
		}

		/**
		 * Adds the value to the key, if it is not there yet. Without check the value must be new: lists that are never
		 * asked for a value need no map of positions then (see {@link IntList}).
		 */
		private boolean add(int key, int value, boolean check) {
			int slot = entries.find(key);
			if (slot < 0) {
				entries.put(key, value);
			}
			else {
				int entry = entries.values[slot];
				if (entry > 0) {
					if (entry == value) return false;
					// the table does not change here, the slot stays valid
					entries.values[slot] = -(addList(new IntList(entry, value)) + 1);
				}
				else {
					IntList list = list(entry);
					if (check) {
						if (list.contains(value)) return false;
						list.add(value);
					}
					else {
						list.append(value);
					}
				}
			}
			valueCount++;
			return true;
		}

		private boolean remove(int key, int value) {
			int slot = entries.find(key);
			if (slot < 0) return false;
			int entry = entries.values[slot];
			if (entry > 0) {
				if (entry != value) return false;
				entries.removeAt(slot);
			}
			else {
				IntList list = list(entry);
				boolean indexed = list.positions != null;
				if (!list.remove(value)) return false;
				if (!indexed && list.positions != null && removalPositions != null) removalPositions.add(list);
				if (list.size == 1) {
					entries.values[slot] = list.data[0];
					removeList(-entry - 1);
				}
			}
			valueCount--;
			return true;
		}

		private void forEach(PairConsumer consumer) {
			int[] keys = entries.keys;
			int[] values = entries.values;
			for (int slot = 0; slot < keys.length; slot++) {
				int key = keys[slot];
				if (key == 0) continue;
				int entry = values[slot];
				if (entry > 0) {
					consumer.accept(key, entry);
				}
				else {
					IntList list = list(entry);
					for (int i = 0; i < list.size; i++) consumer.accept(key, list.data[i]);
				}
			}
		}

		private int addList(IntList list) {
			int index;
			if (freeCount > 0) {
				index = free[--freeCount];
			}
			else {
				if (lists == null) {
					lists = new IntList[4];
				}
				else if (listsUsed == lists.length) {
					lists = Arrays.copyOf(lists, lists.length + (lists.length >> 1));
				}
				index = listsUsed++;
			}
			lists[index] = list;
			return index;
		}

		private void removeList(int index) {
			lists[index] = null;
			if (free == null) {
				free = new int[4];
			}
			else if (freeCount == free.length) {
				free = Arrays.copyOf(free, free.length * 2);
			}
			free[freeCount++] = index;
		}
	}

	/**
	 * The values of the engine by id and the ids of the values, with {@link Value#equals(Object)} of the canonical
	 * values. Id 0 means "unbound". The ids are kept in a table with open addressing and linear probing (0 marks a free
	 * slot) instead of a HashMap: no entry object and no Integer per value, about 12 instead of 60 bytes per value.
	 * Values are never removed, a dictionary that holds too many is replaced, see {@link #compactIfNeeded()}.
	 */
	private static final class Dictionary {
		private Value[] byId = new Value[16];
		private int size = 1; // id 0 is "unbound"
		private int[] table = new int[32];

		/** the value of the given id */
		private Value get(int id) {
			return byId[id];
		}

		/** the number of ids including the unbound id 0 */
		private int size() {
			return size;
		}

		/** the id of the given (canonical) value, 0 if it is unknown */
		private int id(Value value) {
			int mask = table.length - 1;
			for (int slot = hash(value) & mask; ; slot = (slot + 1) & mask) {
				int id = table[slot];
				if (id == 0) return 0;
				if (byId[id].equals(value)) return id;
			}
		}

		/** the id of the given (canonical) value, which is added if it is unknown */
		private int add(Value value) {
			int id = id(value);
			if (id != 0) return id;
			if (size == byId.length) byId = Arrays.copyOf(byId, size * 2);
			id = size++;
			byId[id] = value;
			if (size * 2 > table.length) {
				table = new int[table.length * 2];
				for (int i = 1; i < size; i++) insert(i);
			}
			else {
				insert(id);
			}
			return id;
		}

		private void insert(int id) {
			int mask = table.length - 1;
			int slot = hash(byId[id]) & mask;
			while (table[slot] != 0) slot = (slot + 1) & mask;
			table[slot] = id;
		}

		private static int hash(Value value) {
			int h = value.hashCode() * 0x9E3779B9;
			return h ^ (h >>> 16);
		}
	}

	/**
	 * A map of positive int keys to int values, with open addressing and linear probing; the value 0 means "none".
	 * Adding never moves entries, and a table that grows is replaced by a new one, so iterating the arrays of the
	 * table while adding is safe. Removing moves entries (backward shift).
	 */
	private static final class IntIntMap {
		private int[] keys;
		private int[] values;
		private int size = 0;

		private IntIntMap(int expected) {
			int capacity = 4;
			while (capacity * 3L / 4 < expected) capacity <<= 1;
			keys = new int[capacity];
			values = new int[capacity];
		}

		private static int hash(int key) {
			int hash = key * 0x9E3779B9;
			return hash ^ (hash >>> 16);
		}

		/** the slot of the given key, or -1 */
		private int find(int key) {
			int mask = keys.length - 1;
			for (int slot = hash(key) & mask; ; slot = (slot + 1) & mask) {
				int current = keys[slot];
				if (current == key) return slot;
				if (current == 0) return -1;
			}
		}

		private int get(int key) {
			int slot = find(key);
			return slot < 0 ? 0 : values[slot];
		}

		private void put(int key, int value) {
			int mask = keys.length - 1;
			int slot = hash(key) & mask;
			for (int current; (current = keys[slot]) != 0; slot = (slot + 1) & mask) {
				if (current == key) {
					values[slot] = value;
					return;
				}
			}
			keys[slot] = key;
			values[slot] = value;
			if (++size > (keys.length >> 2) * 3) resize(keys.length << 1);
		}

		private void removeAt(int slot) {
			int mask = keys.length - 1;
			int gap = slot;
			for (int next = (slot + 1) & mask; keys[next] != 0; next = (next + 1) & mask) {
				// move the entry into the gap, if the gap is on its way from its own slot to where it is now
				int home = hash(keys[next]) & mask;
				if (((next - home) & mask) >= ((next - gap) & mask)) {
					keys[gap] = keys[next];
					values[gap] = values[next];
					gap = next;
				}
			}
			keys[gap] = 0;
			values[gap] = 0;
			size--;
		}

		private void resize(int capacity) {
			int[] oldKeys = keys, oldValues = values;
			keys = new int[capacity];
			values = new int[capacity];
			int mask = capacity - 1;
			for (int i = 0; i < oldKeys.length; i++) {
				int key = oldKeys[i];
				if (key == 0) continue;
				int slot = hash(key) & mask;
				while (keys[slot] != 0) slot = (slot + 1) & mask;
				keys[slot] = key;
				values[slot] = oldValues[i];
			}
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

		private int[] data;
		private int size;
		/** value -> position + 1 */
		private IntIntMap positions = null;

		private IntList(int first, int second) {
			data = new int[] { first, second };
			size = 2;
		}

		private boolean contains(int value) {
			if (positions != null) return positions.find(value) >= 0;
			for (int i = 0; i < size; i++) {
				if (data[i] == value) return true;
			}
			return false;
		}

		/** adds without creating the map of positions, for lists that are never asked for a value */
		private void append(int value) {
			if (size == data.length) data = Arrays.copyOf(data, size + Math.max(2, size >> 1));
			data[size++] = value;
			if (positions != null) positions.put(value, size);
		}

		private void add(int value) {
			append(value);
			if (positions == null && size > INDEX_THRESHOLD) index();
		}

		private boolean remove(int value) {
			if (positions == null && size > INDEX_THRESHOLD) index();
			int index = -1;
			if (positions != null) {
				int slot = positions.find(value);
				if (slot >= 0) {
					index = positions.values[slot] - 1;
					positions.removeAt(slot);
				}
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
				if (positions != null) positions.put(last, index + 1);
			}
			return true;
		}

		private void index() {
			positions = new IntIntMap(size);
			for (int i = 0; i < size; i++) positions.put(data[i], i + 1);
		}
	}

	/**
	 * Statements of the visible context as ids, three ints each.
	 */
	private static final class Triples {
		private int[] data = new int[48];
		private int size = 0;

		private void add(int s, int p, int o) {
			int offset = size * 3;
			if (offset + 3 > data.length) {
				long grown = Math.max(offset + 3L, data.length + ((long) data.length >> 1));
				if (grown > Integer.MAX_VALUE - 8) throw new OutOfMemoryError("Too many statements: " + size);
				data = Arrays.copyOf(data, (int) grown);
			}
			data[offset] = s;
			data[offset + 1] = p;
			data[offset + 2] = o;
			size++;
		}

		private Fact get(int index) {
			int offset = index * 3;
			return new Fact(VISIBLE, data[offset], data[offset + 1], data[offset + 2]);
		}
	}

	/**
	 * Statements created when they are read, from triples of ids and the values of the ids. The list keeps the values
	 * it was created with, the engine replaces them when it forgets all statements (see {@link #clear()}), so the list
	 * stays valid after that.
	 */
	private static final class StatementList extends AbstractList<Statement> implements RandomAccess {
		private final Triples triples;
		private final Dictionary values;
		private final ValueFactory valueFactory;

		private StatementList(Triples triples, Dictionary values, ValueFactory valueFactory) {
			this.triples = triples;
			this.values = values;
			this.valueFactory = valueFactory;
		}

		@Override
		public Statement get(int index) {
			Objects.checkIndex(index, triples.size);
			int offset = index * 3;
			int[] data = triples.data;
			return valueFactory.createStatement((Resource) values.get(data[offset]), (IRI) values.get(data[offset + 1]),
					values.get(data[offset + 2]));
		}

		@Override
		public int size() {
			return triples.size;
		}
	}

	/**
	 * A queue of statements as ids, four ints each (context, subject, predicate, object), in a ring buffer.
	 */
	private static final class IntQueue {
		private static final int INITIAL = 64;

		/** the length is a power of two, head and tail are multiples of four, so an entry never wraps */
		private int[] data = new int[INITIAL];
		private int head = 0;
		private int tail = 0;
		private int size = 0;

		private void add(int graph, int s, int p, int o) {
			if (size == data.length) grow();
			data[tail] = graph;
			data[tail + 1] = s;
			data[tail + 2] = p;
			data[tail + 3] = o;
			tail = (tail + 4) & (data.length - 1);
			size += 4;
		}

		/** takes the first entry into the given array, returns false if the queue is empty */
		private boolean poll(int[] into) {
			if (size == 0) return false;
			System.arraycopy(data, head, into, 0, 4);
			head = (head + 4) & (data.length - 1);
			size -= 4;
			return true;
		}

		private boolean isEmpty() {
			return size == 0;
		}

		private void clear() {
			head = tail = size = 0;
			if (data.length > INITIAL) data = new int[INITIAL];
		}

		private void grow() {
			int[] grown = new int[data.length << 1];
			int first = Math.min(size, data.length - head);
			System.arraycopy(data, head, grown, 0, first);
			System.arraycopy(data, 0, grown, first, size - first);
			data = grown;
			head = 0;
			tail = size;
		}
	}
}
