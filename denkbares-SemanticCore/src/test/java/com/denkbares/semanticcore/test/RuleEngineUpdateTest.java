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

package com.denkbares.semanticcore.test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.OWL;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.junit.Test;

import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedConfig;
import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedPropertyChainsConfig;
import com.denkbares.semanticcore.inference.rules.PieRuleSet;
import com.denkbares.semanticcore.inference.rules.RuleEngine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests the incremental removal of {@link RuleEngine#update} ("delete and rederive") against inferring everything
 * anew: random small ontologies with all constructs the OWL-Horst rules know, then random removals and additions.
 * After every step the engine, including the helper statements of the rule contexts, has to equal an engine that
 * loaded the explicit statements anew, and a store that applied the reported changes has to hold the same
 * statements.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 02.12.2026
 */
public class RuleEngineUpdateTest {

	private static final ValueFactory vf = SimpleValueFactory.getInstance();
	private static final String EX = "urn:x:";
	private static final IRI TRANSITIVE_OVER = vf.createIRI("http://proton.semanticweb.org/protonsys#transitiveOver");

	private static final int SEEDS = Integer.getInteger("ruleEngine.seeds", 150);
	private static final int STEPS = 25;

	@Test
	public void randomUpdatesHorst() {
		randomUpdates(OwlHorstRdf4jOptimizedConfig.RULE_SET);
	}

	@Test
	public void randomUpdatesHorstWithPropertyChains() {
		randomUpdates(OwlHorstRdf4jOptimizedPropertyChainsConfig.RULE_SET);
	}

	/**
	 * With a small limit for the incremental removal, the engine also falls back to inferring everything anew.
	 */
	@Test
	public void randomUpdatesWithFallback() {
		System.setProperty(RuleEngine.OVERDELETE_MINIMUM_PROPERTY, "0");
		try {
			int complete = randomUpdates(OwlHorstRdf4jOptimizedPropertyChainsConfig.RULE_SET);
			assertTrue("no update fell back to inferring everything anew", complete > 0);
		}
		finally {
			System.clearProperty(RuleEngine.OVERDELETE_MINIMUM_PROPERTY);
		}
	}

	/**
	 * Long lists in the indexes (more than 32 values) keep the position of each value for removals; random removals
	 * and additions on classes with many instances and a long chain of a transitive property.
	 */
	@Test
	public void longLists() {
		PieRuleSet ruleSet = PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET);
		Random random = new Random(7);
		Set<Statement> explicit = new LinkedHashSet<>();
		explicit.add(vf.createStatement(iri("t"), RDF.TYPE, OWL.TRANSITIVEPROPERTY));
		for (int i = 0; i < 4; i++) explicit.add(vf.createStatement(iri("C" + i), RDFS.SUBCLASSOF, iri("C" + (i + 1))));
		for (int i = 0; i < 300; i++) {
			explicit.add(vf.createStatement(iri("n" + i), RDF.TYPE, iri("C" + random.nextInt(4))));
			explicit.add(vf.createStatement(iri("n" + i), iri("t"), iri("n" + (i + 1))));
		}
		RuleEngine engine = new RuleEngine(ruleSet);
		engine.load(explicit);
		for (int step = 0; step < 40; step++) {
			List<Statement> current = new ArrayList<>(explicit);
			Set<Statement> removed = new LinkedHashSet<>();
			for (int i = random.nextInt(10); i >= 0; i--) removed.add(current.get(random.nextInt(current.size())));
			Set<Statement> added = new LinkedHashSet<>();
			for (int i = random.nextInt(10); i >= 0; i--) {
				int n = random.nextInt(300);
				Statement statement = random.nextBoolean()
						? vf.createStatement(iri("n" + n), RDF.TYPE, iri("C" + random.nextInt(5)))
						: vf.createStatement(iri("n" + n), iri("t"), iri("n" + random.nextInt(300)));
				if (!removed.contains(statement)) added.add(statement);
			}
			explicit.removeAll(removed);
			explicit.addAll(added);
			engine.update(removed, added);
			RuleEngine fresh = new RuleEngine(ruleSet);
			fresh.load(explicit);
			assertEquals("step " + step, fresh.describeAllStatements(), engine.describeAllStatements());
		}
	}

	/**
	 * Values no statement uses any more are dropped from time to time (the engine is built anew from its explicit
	 * statements), the statements stay the same.
	 */
	@Test
	public void valuesOfRemovedStatementsAreDropped() {
		System.setProperty(RuleEngine.COMPACT_MINIMUM_PROPERTY, "100");
		try {
			PieRuleSet ruleSet = PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET);
			RuleEngine engine = new RuleEngine(ruleSet);
			Statement type = vf.createStatement(iri("x"), RDF.TYPE, iri("A"));
			Statement subClass = vf.createStatement(iri("A"), RDFS.SUBCLASSOF, iri("B"));
			Statement label = vf.createStatement(iri("x"), RDFS.LABEL, vf.createLiteral("label 0"));
			engine.load(List.of(type, subClass, label));
			int max = 0;
			for (int i = 1; i <= 2000; i++) {
				Statement next = vf.createStatement(iri("x"), RDFS.LABEL, vf.createLiteral("label " + i));
				RuleEngine.Update update = engine.update(List.of(label), List.of(next));
				assertFalse(update.complete());
				label = next;
				max = Math.max(max, engine.getValueCount());
			}
			assertTrue("the dictionary grew to " + max + " values", max < 2 * (3 * engine.size() + 100) + 200);
			RuleEngine fresh = new RuleEngine(ruleSet);
			fresh.load(List.of(type, subClass, label));
			assertEquals(fresh.describeAllStatements(), engine.describeAllStatements());
		}
		finally {
			System.clearProperty(RuleEngine.COMPACT_MINIMUM_PROPERTY);
		}
	}

	/**
	 * Removing a statement that is still derivable keeps it, as inferred statement.
	 */
	@Test
	public void removedExplicitStatementStaysIfDerivable() {
		RuleEngine engine = new RuleEngine(PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET));
		Statement subClass = vf.createStatement(iri("A"), RDFS.SUBCLASSOF, iri("B"));
		Statement typeA = vf.createStatement(iri("x"), RDF.TYPE, iri("A"));
		Statement typeB = vf.createStatement(iri("x"), RDF.TYPE, iri("B"));
		engine.load(List.of(subClass, typeA, typeB));
		RuleEngine.Update update = engine.update(List.of(typeB), List.of());
		assertFalse(update.complete());
		assertTrue(update.added().contains(typeB));
		assertFalse(update.removed().contains(typeB));
		assertTrue(engine.getStatements().contains(typeB));

		update = engine.update(List.of(subClass), List.of());
		assertTrue(update.removed().contains(typeB));
		assertFalse(engine.getStatements().contains(typeB));
	}

	/**
	 * A cycle of derivations must not keep itself alive: x p y and y p x with a symmetric p, the explicit ones
	 * removed.
	 */
	@Test
	public void cyclesDoNotSupportThemselves() {
		RuleEngine engine = new RuleEngine(PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET));
		Statement symmetric = vf.createStatement(iri("p"), RDF.TYPE, OWL.SYMMETRICPROPERTY);
		Statement xy = vf.createStatement(iri("x"), iri("p"), iri("y"));
		engine.load(List.of(symmetric, xy));
		assertTrue(engine.getStatements().contains(vf.createStatement(iri("y"), iri("p"), iri("x"))));
		RuleEngine.Update update = engine.update(List.of(xy), List.of());
		assertFalse(engine.getStatements().contains(xy));
		assertFalse(engine.getStatements().contains(vf.createStatement(iri("y"), iri("p"), iri("x"))));
		assertTrue(update.removed().contains(vf.createStatement(iri("y"), iri("p"), iri("x"))));
	}

	private int randomUpdates(String ruleSetResource) {
		PieRuleSet ruleSet = PieRuleSet.fromResource(ruleSetResource);
		int incremental = 0, complete = 0;
		for (int seed = 0; seed < SEEDS; seed++) {
			Random random = new Random(seed);
			Set<Statement> explicit = new LinkedHashSet<>();
			for (int i = 0; i < 20 + random.nextInt(20); i++) explicit.add(randomStatement(random));
			RuleEngine engine = new RuleEngine(ruleSet);
			Set<Statement> store = new HashSet<>(engine.load(explicit));
			for (int step = 0; step < STEPS; step++) {
				List<Statement> current = new ArrayList<>(explicit);
				Set<Statement> removed = new LinkedHashSet<>();
				int removals = random.nextInt(10) == 0 ? current.size() / 2 : random.nextInt(5);
				for (int i = 0; i < removals && !current.isEmpty(); i++) {
					removed.add(current.remove(random.nextInt(current.size())));
				}
				Set<Statement> added = new LinkedHashSet<>();
				int additions = random.nextInt(5);
				for (int i = 0; i < additions; i++) {
					Statement statement = randomStatement(random);
					if (!removed.contains(statement)) added.add(statement);
				}
				explicit.removeAll(removed);
				explicit.addAll(added);

				RuleEngine.Update update = engine.update(removed, added);
				if (update.complete()) {
					complete++;
					store = new HashSet<>(update.added());
				}
				else {
					incremental++;
					update.removed().forEach(store::remove);
					store.addAll(update.added());
				}

				RuleEngine fresh = new RuleEngine(ruleSet);
				fresh.load(explicit);
				String context = "seed " + seed + ", step " + step + ", removed " + removed + ", added " + added;
				assertEquals("engine differs, " + context, fresh.describeAllStatements(), engine.describeAllStatements());
				Set<Statement> stored = new HashSet<>(store);
				stored.addAll(explicit);
				assertEquals("store differs, " + context, fresh.getStatements(), stored);
			}
		}
		assertTrue("too few incremental updates: " + incremental, incremental > SEEDS * STEPS / 2);
		System.out.println(ruleSetResource + ": " + incremental + " incremental and " + complete + " complete updates");
		return complete;
	}

	private static Statement randomStatement(Random random) {
		IRI c = cls(random), d = cls(random), p = prop(random), q = prop(random);
		Resource x = individual(random), y = individual(random);
		IRI list = iri("l" + random.nextInt(4));
		return switch (random.nextInt(20)) {
			case 0, 1 -> vf.createStatement(c, RDFS.SUBCLASSOF, d);
			case 2 -> vf.createStatement(p, RDFS.SUBPROPERTYOF, q);
			case 3, 4 -> vf.createStatement(x, RDF.TYPE, c);
			case 5, 6, 7 -> vf.createStatement(x, p, y);
			case 8 -> vf.createStatement(x, p, literal(random));
			case 9 -> vf.createStatement(p, RDF.TYPE, random.nextBoolean() ? OWL.TRANSITIVEPROPERTY : OWL.SYMMETRICPROPERTY);
			case 10 -> vf.createStatement(p, OWL.INVERSEOF, q);
			case 11 -> vf.createStatement(p, random.nextBoolean() ? RDFS.DOMAIN : RDFS.RANGE, c);
			case 12 -> random.nextBoolean() ? vf.createStatement(c, OWL.EQUIVALENTCLASS, d) : vf.createStatement(p, OWL.EQUIVALENTPROPERTY, q);
			case 13 -> restriction(random, c, d, p, x);
			case 14 -> vf.createStatement(p, RDF.TYPE, random.nextBoolean() ? OWL.FUNCTIONALPROPERTY : OWL.INVERSEFUNCTIONALPROPERTY);
			case 15 -> vf.createStatement(x, OWL.SAMEAS, y);
			case 16 -> random.nextBoolean() ? vf.createStatement(c, OWL.INTERSECTIONOF, list) : vf.createStatement(p, OWL.PROPERTYCHAINAXIOM, list);
			case 17 -> vf.createStatement(list, RDF.FIRST, random.nextBoolean() ? c : p);
			case 18 -> vf.createStatement(list, RDF.REST, random.nextInt(3) == 0 ? RDF.NIL : iri("l" + random.nextInt(4)));
			default -> vf.createStatement(p, TRANSITIVE_OVER, q);
		};
	}

	private static Value literal(Random random) {
		return switch (random.nextInt(4)) {
			case 0 -> vf.createLiteral(random.nextBoolean() ? "a" : "b");
			case 1 -> vf.createLiteral(random.nextInt(2));
			case 2 -> vf.createLiteral("a", random.nextBoolean() ? "de" : "en");
			default -> vf.createLiteral("1", org.eclipse.rdf4j.model.vocabulary.XSD.INTEGER);
		};
	}

	private static Statement restriction(Random random, Resource c, Resource d, IRI p, Value x) {
		return switch (random.nextInt(4)) {
			case 0 -> vf.createStatement(c, OWL.ONPROPERTY, p);
			case 1 -> vf.createStatement(c, OWL.SOMEVALUESFROM, d);
			case 2 -> vf.createStatement(c, OWL.ALLVALUESFROM, d);
			default -> vf.createStatement(c, OWL.HASVALUE, x);
		};
	}

	private static IRI cls(Random random) {
		return iri("C" + random.nextInt(6));
	}

	private static IRI prop(Random random) {
		return iri("p" + random.nextInt(5));
	}

	/** individuals: mostly IRIs, some blank nodes */
	private static Resource individual(Random random) {
		int i = random.nextInt(9);
		return i < 7 ? iri("i" + i) : vf.createBNode("b" + i);
	}

	private static IRI iri(String name) {
		return vf.createIRI(EX + name);
	}
}
