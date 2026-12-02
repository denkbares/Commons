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
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.OWL;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.Test;

import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedConfig;
import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedPropertyChainsConfig;
import com.denkbares.semanticcore.inference.rules.PieRuleSet;
import com.denkbares.semanticcore.inference.rules.RuleEngine;
import com.denkbares.semanticcore.inference.rules.RuleSetInferencer;
import com.denkbares.semanticcore.inference.rules.RuleSetInferencerConnection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The OWL-Horst rule set of the {@link RuleSetInferencer}: the rules CBX ontologies rely on, the property chains, and
 * that incremental adding, removing and rolling back give the same closure as inferring everything at once.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class RuleSetInferencerTest {

	private static final ValueFactory vf = SimpleValueFactory.getInstance();
	private static final String NS = "http://example.org/test#";
	private static final IRI SSC_TYPE = iri("type");
	private static final IRI SSC_SUBCLASS_OF = iri("subClassOf");

	private static IRI iri(String name) {
		return vf.createIRI(NS + name);
	}

	private static Statement st(IRI s, IRI p, org.eclipse.rdf4j.model.Value o) {
		return vf.createStatement(s, p, o);
	}

	private static PieRuleSet horst() {
		return PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET);
	}

	private static Set<Statement> closure(PieRuleSet ruleSet, List<Statement> explicit) {
		Set<Statement> all = new HashSet<>(explicit);
		all.addAll(new RuleEngine(ruleSet).load(explicit));
		return all;
	}

	@Test
	public void parsesTheRuleSets() {
		assertEquals(28, horst().getRules().size());
		assertEquals(31, PieRuleSet.fromResource(OwlHorstRdf4jOptimizedPropertyChainsConfig.RULE_SET).getRules().size());
		assertTrue(horst().getAxioms().size() > 40);
	}

	/**
	 * Like ssc:type and ssc:subClassOf of the CBX ontologies: sub-properties of rdf:type and rdfs:subClassOf, the
	 * types have to follow the class hierarchy made of them.
	 */
	@Test
	public void subPropertiesOfTypeAndSubClassOf() {
		IRI a = iri("a"), unit = iri("Unit"), component = iri("Component"), concept = iri("Concept");
		Set<Statement> all = closure(horst(), List.of(
				st(SSC_TYPE, RDFS.SUBPROPERTYOF, RDF.TYPE),
				st(SSC_SUBCLASS_OF, RDFS.SUBPROPERTYOF, RDFS.SUBCLASSOF),
				st(unit, SSC_SUBCLASS_OF, component),
				st(component, SSC_SUBCLASS_OF, concept),
				st(a, SSC_TYPE, unit)));
		assertTrue(all.contains(st(a, RDF.TYPE, unit)));
		assertTrue(all.contains(st(unit, RDFS.SUBCLASSOF, concept)));
		assertTrue(all.contains(st(a, RDF.TYPE, component)));
		assertTrue(all.contains(st(a, RDF.TYPE, concept)));
	}

	@Test
	public void transitiveInverseAndSymmetricProperties() {
		IRI part = iri("subComponentOf"), partTransitive = iri("subComponentOfTransitive"), has = iri("hasSubComponent");
		IRI near = iri("near"), a = iri("a"), b = iri("b"), c = iri("c");
		Set<Statement> all = closure(horst(), List.of(
				st(partTransitive, RDF.TYPE, OWL.TRANSITIVEPROPERTY),
				st(part, RDFS.SUBPROPERTYOF, partTransitive),
				st(has, OWL.INVERSEOF, part),
				st(near, RDF.TYPE, OWL.SYMMETRICPROPERTY),
				st(a, part, b), st(b, part, c), st(a, near, c)));
		assertTrue(all.contains(st(a, partTransitive, c)));
		assertFalse(all.contains(st(a, part, c)));
		assertTrue(all.contains(st(c, has, b)));
		assertTrue(all.contains(st(c, near, a)));
	}

	@Test
	public void restrictions() {
		IRI restriction = iri("R"), some = iri("S"), all = iri("A"), p = iri("p"), x = iri("x"), y = iri("y"), value = iri("v");
		IRI target = iri("Target");
		Set<Statement> closure = closure(horst(), List.of(
				st(restriction, OWL.ONPROPERTY, p), st(restriction, OWL.HASVALUE, value),
				st(some, OWL.ONPROPERTY, p), st(some, OWL.SOMEVALUESFROM, target),
				st(all, OWL.ONPROPERTY, p), st(all, OWL.ALLVALUESFROM, target),
				st(x, p, value), st(value, RDF.TYPE, target), st(y, RDF.TYPE, all), st(y, p, x)));
		assertTrue(closure.contains(st(x, RDF.TYPE, restriction)));
		assertTrue(closure.contains(st(x, RDF.TYPE, some)));
		assertTrue(closure.contains(st(x, RDF.TYPE, target)));
	}

	@Test
	public void propertyChainsOnlyWithTheChainRuleSet() {
		IRI uncle = iri("uncle"), parent = iri("parent"), brother = iri("brother"), a = iri("a"), b = iri("b"), c = iri("c");
		org.eclipse.rdf4j.model.BNode list1 = vf.createBNode(), list2 = vf.createBNode();
		List<Statement> explicit = List.of(
				vf.createStatement(uncle, OWL.PROPERTYCHAINAXIOM, list1),
				vf.createStatement(list1, RDF.FIRST, parent), vf.createStatement(list1, RDF.REST, list2),
				vf.createStatement(list2, RDF.FIRST, brother), vf.createStatement(list2, RDF.REST, RDF.NIL),
				st(a, parent, b), st(b, brother, c));
		assertTrue(closure(PieRuleSet.fromResource(OwlHorstRdf4jOptimizedPropertyChainsConfig.RULE_SET), explicit).contains(st(a, uncle, c)));
		assertFalse(closure(horst(), explicit).contains(st(a, uncle, c)));
	}

	/**
	 * Adding the statements in random portions has to give the same closure as inferring from all of them at once.
	 */
	@Test
	public void incrementalAddingGivesTheSameClosure() {
		List<Statement> explicit = randomOntology(new Random(4711));
		Set<Statement> expected = closure(horst(), explicit);
		for (int round = 0; round < 10; round++) {
			List<Statement> shuffled = new ArrayList<>(explicit);
			Collections.shuffle(shuffled, new Random(round));
			RuleEngine engine = new RuleEngine(horst());
			Set<Statement> actual = new HashSet<>(engine.load(List.of()));
			int from = 0;
			Random random = new Random(round);
			while (from < shuffled.size()) {
				int to = Math.min(shuffled.size(), from + 1 + random.nextInt(20));
				List<Statement> portion = shuffled.subList(from, to);
				actual.addAll(portion);
				actual.addAll(engine.add(portion));
				from = to;
			}
			assertEquals(expected, actual);
		}
	}

	/**
	 * The inferencer in a repository: inferred statements appear, are removed with the statements they were inferred
	 * from, and a rolled back transaction leaves no trace.
	 */
	@Test
	public void inferencerInARepository() {
		SailRepository repository = new SailRepository(new RuleSetInferencer(new MemoryStore(), OwlHorstRdf4jOptimizedConfig.RULE_SET));
		repository.init();
		try (RepositoryConnection connection = repository.getConnection()) {
			IRI a = iri("a"), unit = iri("Unit"), concept = iri("Concept");
			connection.add(SSC_TYPE, RDFS.SUBPROPERTYOF, RDF.TYPE);
			connection.add(SSC_SUBCLASS_OF, RDFS.SUBPROPERTYOF, RDFS.SUBCLASSOF);
			connection.add(unit, SSC_SUBCLASS_OF, concept);
			connection.add(a, SSC_TYPE, unit);
			assertTrue(connection.hasStatement(a, RDF.TYPE, concept, true));
			assertFalse(connection.hasStatement(a, RDF.TYPE, concept, false));

			connection.remove(unit, SSC_SUBCLASS_OF, concept);
			assertFalse(connection.hasStatement(a, RDF.TYPE, concept, true));
			assertTrue(connection.hasStatement(a, RDF.TYPE, unit, true));

			connection.begin();
			connection.add(unit, SSC_SUBCLASS_OF, concept);
			assertTrue(connection.hasStatement(a, RDF.TYPE, concept, true));
			connection.rollback();
			assertFalse(connection.hasStatement(a, RDF.TYPE, concept, true));

			connection.add(unit, SSC_SUBCLASS_OF, concept);
			assertTrue(connection.hasStatement(a, RDF.TYPE, concept, true));
		}
		finally {
			repository.shutDown();
		}
	}

	/**
	 * Random transactions on a repository: removals and additions, statements added and removed again in the same
	 * transaction, the same statement in two contexts, rollbacks and clears. After each transaction the repository
	 * has to hold exactly what inferring everything anew from its explicit statements gives, and the verification of
	 * the connection must not have found a difference.
	 */
	@Test
	public void randomTransactionsInARepository() {
		randomTransactionsInARepository(OwlHorstRdf4jOptimizedConfig.RULE_SET);
	}

	@Test
	public void randomTransactionsInARepositoryWithPropertyChains() {
		randomTransactionsInARepository(OwlHorstRdf4jOptimizedPropertyChainsConfig.RULE_SET);
	}

	private void randomTransactionsInARepository(String ruleSet) {
		System.setProperty(RuleSetInferencerConnection.VERIFY_PROPERTY, "true");
		int failuresBefore = RuleSetInferencer.getVerifyFailures();
		int verificationsBefore = RuleSetInferencer.getVerifications();
		SailRepository repository = new SailRepository(new RuleSetInferencer(new MemoryStore(), ruleSet));
		repository.init();
		try (RepositoryConnection connection = repository.getConnection()) {
			Random random = new Random(4711);
			IRI context = iri("context");
			connection.add(randomOntology(random));
			List<Statement> pool = randomOntology(new Random(42));
			for (int step = 0; step < 200; step++) {
				connection.begin();
				List<Statement> current = new ArrayList<>();
				connection.getStatements(null, null, null, false).forEach(current::add);
				for (int i = random.nextInt(6); i > 0 && !current.isEmpty(); i--) {
					Statement statement = current.get(random.nextInt(current.size()));
					connection.remove(statement.getSubject(), statement.getPredicate(), statement.getObject(), statement.getContext());
					// RDF4J reports a second remove again, as long as nothing is read in between
					if (random.nextInt(6) == 0) connection.remove(statement.getSubject(), statement.getPredicate(), statement.getObject());
					if (random.nextInt(6) == 0) connection.add(statement);
					if (random.nextInt(4) == 0) connection.hasStatement(null, null, null, true); // flushes the changes
				}
				for (int i = random.nextInt(6); i > 0; i--) {
					Statement statement = pool.get(random.nextInt(pool.size()));
					if (random.nextInt(5) == 0) {
						// also in a context: removing it from one context must keep it
						connection.add(statement, context);
					}
					connection.add(statement);
					if (random.nextInt(6) == 0) connection.add(statement);
					// remove from all contexts, only from the default graph, or only from the context
					if (random.nextInt(8) == 0) connection.remove(statement);
					if (random.nextInt(8) == 0) connection.remove(statement, (Resource) null);
					if (random.nextInt(8) == 0) connection.remove(statement, context);
					if (random.nextInt(4) == 0) connection.hasStatement(null, null, null, true); // flushes the changes
				}
				if (random.nextInt(25) == 0) connection.clear(context);
				if (random.nextInt(10) == 0) {
					connection.rollback();
				}
				else {
					connection.commit();
				}
				assertEquals("step " + step, inferAnew(connection, ruleSet), triples(connection, true));
			}
		}
		finally {
			repository.shutDown();
			System.clearProperty(RuleSetInferencerConnection.VERIFY_PROPERTY);
		}
		assertTrue(RuleSetInferencer.getVerifications() > verificationsBefore);
		assertEquals(failuresBefore, RuleSetInferencer.getVerifyFailures());
	}

	private static Set<Statement> inferAnew(RepositoryConnection connection, String ruleSet) {
		RuleEngine engine = new RuleEngine(PieRuleSet.fromResource(ruleSet));
		engine.load(triples(connection, false));
		return engine.getStatements();
	}

	private static Set<Statement> triples(RepositoryConnection connection, boolean includeInferred) {
		Set<Statement> triples = new HashSet<>();
		connection.getStatements(null, null, null, includeInferred)
				.forEach(statement -> triples.add(RuleEngine.canonical(statement)));
		return triples;
	}

	private static List<Statement> randomOntology(Random random) {
		List<Statement> statements = new ArrayList<>();
		statements.add(st(SSC_TYPE, RDFS.SUBPROPERTYOF, RDF.TYPE));
		statements.add(st(SSC_SUBCLASS_OF, RDFS.SUBPROPERTYOF, RDFS.SUBCLASSOF));
		statements.add(st(iri("t"), RDF.TYPE, OWL.TRANSITIVEPROPERTY));
		statements.add(st(iri("p0"), RDFS.SUBPROPERTYOF, iri("t")));
		statements.add(st(iri("i"), OWL.INVERSEOF, iri("p0")));
		statements.add(st(iri("p1"), RDFS.DOMAIN, iri("C0")));
		statements.add(st(iri("p1"), RDFS.RANGE, iri("C1")));
		for (int i = 0; i < 12; i++) {
			statements.add(st(iri("C" + i), random.nextBoolean() ? SSC_SUBCLASS_OF : RDFS.SUBCLASSOF, iri("C" + random.nextInt(12))));
		}
		for (int i = 0; i < 80; i++) {
			IRI subject = iri("x" + random.nextInt(30));
			switch (random.nextInt(4)) {
				case 0 -> statements.add(st(subject, SSC_TYPE, iri("C" + random.nextInt(12))));
				case 1 -> statements.add(st(subject, iri("p0"), iri("x" + random.nextInt(30))));
				case 2 -> statements.add(st(subject, iri("p1"), iri("x" + random.nextInt(30))));
				default -> statements.add(st(subject, RDF.TYPE, iri("C" + random.nextInt(12))));
			}
		}
		return statements;
	}
}
