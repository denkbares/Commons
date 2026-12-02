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

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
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
import com.denkbares.semanticcore.inference.rules.PieRuleSet;
import com.denkbares.semanticcore.inference.rules.RuleEngine;
import com.denkbares.semanticcore.inference.rules.RuleSetInferencer;
import com.denkbares.semanticcore.inference.rules.RuleSetInferencerConnection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Transactions on a repository with the {@link RuleSetInferencer} that touch the same statement several times, read
 * between changes, change axioms, or overlap with other transactions. After each transaction the repository has to
 * hold exactly what inferring everything anew from its explicit statements gives.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 02.12.2026
 */
public class RuleSetInferencerTransactionTest {

	private static final ValueFactory vf = SimpleValueFactory.getInstance();
	private static final String NS = "urn:t:";
	private static final IRI A = iri("A"), B = iri("B"), C = iri("C"), X = iri("x"), CONTEXT = iri("context");
	private static final Statement BC = vf.createStatement(B, RDFS.SUBCLASSOF, C);
	private static final Statement AB = vf.createStatement(A, RDFS.SUBCLASSOF, B);
	private static final Statement XA = vf.createStatement(X, RDF.TYPE, A);
	private static final Statement XB = vf.createStatement(X, RDF.TYPE, B);

	/**
	 * RDF4J reports a second remove (or add) of the same statement again, as long as nothing is read in between.
	 */
	@Test
	public void sameStatementSeveralTimes() {
		assertScenario("new: add, remove, remove, add", c -> {
		}, c -> {
			c.add(BC);
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.add(BC);
		});
		assertScenario("new: add, remove all, remove in default graph, add", c -> {
		}, c -> {
			c.add(BC);
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.remove(BC, (Resource) null);
			c.add(BC);
		});
		assertScenario("new: add, remove with wildcards twice, add", c -> {
		}, c -> {
			c.add(BC);
			c.remove(B, RDFS.SUBCLASSOF, null);
			c.remove(B, null, null);
			c.add(BC);
		});
		assertScenario("new: add, add, remove", c -> {
		}, c -> {
			c.add(BC);
			c.add(BC);
			c.remove(B, RDFS.SUBCLASSOF, C);
		});
		assertScenario("existing: remove, add, add, remove", c -> c.add(BC), c -> {
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.add(BC);
			c.add(BC);
			c.remove(B, RDFS.SUBCLASSOF, C);
		});
		assertScenario("existing: remove, remove, add", c -> c.add(BC), c -> {
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.add(BC);
		});
		assertScenario("existing: add again twice, remove, add", c -> c.add(BC), c -> {
			c.add(BC);
			c.add(BC);
			c.remove(B, RDFS.SUBCLASSOF, C);
			c.add(BC);
		});
	}

	/**
	 * Reading flushes the changes, so the inferencer updates several times in one transaction.
	 */
	@Test
	public void readingBetweenChanges() {
		Consumer<RepositoryConnection> derivable = c -> {
			c.add(AB);
			c.add(XA);
			c.add(XB);
		};
		assertScenario("explicit and derivable: remove, read, add, read, remove", derivable, c -> {
			c.remove(X, RDF.TYPE, B);
			read(c);
			c.add(XB);
			read(c);
			c.remove(X, RDF.TYPE, B);
		});
		assertScenario("explicit and derivable: remove, read, remove the support", derivable, c -> {
			c.remove(X, RDF.TYPE, B);
			read(c);
			c.remove(A, RDFS.SUBCLASSOF, B);
		});
		assertScenario("inferred: add explicitly, read, remove", c -> {
			c.add(AB);
			c.add(XA);
		}, c -> {
			c.add(XB);
			read(c);
			c.remove(X, RDF.TYPE, B);
		});
		assertScenario("remove the support, read, add it again", c -> {
			c.add(AB);
			c.add(XA);
		}, c -> {
			c.remove(A, RDFS.SUBCLASSOF, B);
			read(c);
			c.add(AB);
		});
		assertScenario("explicit and derivable in a context: clear the context", c -> {
			c.add(AB);
			c.add(XA);
			c.add(XB, CONTEXT);
		}, c -> c.clear(CONTEXT));
		assertScenario("explicit and derivable in a context: remove from the context, add to the default graph", c -> {
			c.add(AB);
			c.add(XA);
			c.add(XB, CONTEXT);
		}, c -> {
			c.remove(XB, CONTEXT);
			c.add(XB);
		});
	}

	/**
	 * An axiom of the rule set added as explicit statement and removed again stays, as inferred statement.
	 */
	@Test
	public void explicitAxiom() {
		Statement axiom = vf.createStatement(RDFS.SUBCLASSOF, RDF.TYPE, OWL.TRANSITIVEPROPERTY);
		RuleEngine engine = new RuleEngine(PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET));
		engine.load(List.of(axiom));
		RuleEngine.Update update = engine.update(List.of(axiom), List.of());
		assertTrue(update.added().contains(axiom));
		assertFalse(update.removed().contains(axiom));

		assertScenario("axiom added and removed in one transaction", c -> {
		}, c -> {
			c.add(axiom);
			c.remove(axiom);
		});
		assertScenario("axiom removed", c -> c.add(axiom), c -> c.remove(axiom));
		assertScenario("axiom removed, read, added again", c -> c.add(axiom), c -> {
			c.remove(axiom);
			read(c);
			c.add(axiom);
		});
	}

	/**
	 * A second transaction begins and reads, then a first one commits a change in another thread, then the second
	 * one changes something. With snapshot isolation the second transaction holds the lock of the inferencer from
	 * its begin, so the first one waits.
	 */
	@Test
	public void overlappingTransactions() throws Exception {
		for (IsolationLevel level : List.of(IsolationLevels.SNAPSHOT_READ, IsolationLevels.SNAPSHOT, IsolationLevels.SERIALIZABLE)) {
			for (boolean remove : List.of(true, false)) {
				SailRepository repository = repository();
				try (RepositoryConnection first = repository.getConnection(); RepositoryConnection second = repository.getConnection()) {
					first.add(XA);
					second.begin(level);
					read(second);
					AtomicReference<Throwable> failure = new AtomicReference<>();
					Thread other = new Thread(() -> {
						try {
							first.add(AB);
						}
						catch (Throwable e) {
							failure.set(e);
						}
					});
					other.start();
					other.join(200); // with snapshot isolation it waits for the second transaction
					if (remove) second.remove(XA);
					else second.add(iri("y"), RDF.TYPE, A);
					second.commit();
					other.join(10_000);
					assertFalse(other.isAlive());
					if (failure.get() != null) throw new AssertionError(failure.get());
					assertEquals(level + ", remove " + remove, inferAnew(first), triples(first, true));
				}
				finally {
					repository.shutDown();
				}
			}
		}
	}

	/**
	 * A connection that commits nothing while another one writes is not verified after its commit (it would see the
	 * engine with the changes of the other one, which are not committed yet).
	 */
	@Test
	public void verificationOnlyForWritingTransactions() {
		System.setProperty(RuleSetInferencerConnection.VERIFY_PROPERTY, "true");
		int failures = RuleSetInferencer.getVerifyFailures();
		SailRepository repository = repository();
		try (RepositoryConnection writer = repository.getConnection(); RepositoryConnection reader = repository.getConnection()) {
			writer.add(XA);
			writer.begin();
			writer.add(AB);
			read(writer);
			reader.begin();
			read(reader);
			reader.commit();
			writer.commit();
			assertEquals(failures, RuleSetInferencer.getVerifyFailures());
		}
		finally {
			repository.shutDown();
			System.clearProperty(RuleSetInferencerConnection.VERIFY_PROPERTY);
		}
	}

	private static void assertScenario(String name, Consumer<RepositoryConnection> setup, Consumer<RepositoryConnection> transaction) {
		SailRepository repository = repository();
		try (RepositoryConnection connection = repository.getConnection()) {
			connection.add(iri("z"), RDFS.LABEL, vf.createLiteral("z"));
			setup.accept(connection);
			connection.begin();
			transaction.accept(connection);
			connection.commit();
			assertEquals(name, inferAnew(connection), triples(connection, true));
			// and the engine knows the state: a further change gives the right result, too
			connection.add(iri("y"), RDF.TYPE, A);
			connection.remove(iri("y"), RDF.TYPE, A);
			assertEquals(name + ", after a further change", inferAnew(connection), triples(connection, true));
		}
		finally {
			repository.shutDown();
		}
	}

	private static SailRepository repository() {
		SailRepository repository = new SailRepository(new RuleSetInferencer(new MemoryStore(), OwlHorstRdf4jOptimizedConfig.RULE_SET));
		repository.init();
		return repository;
	}

	private static void read(RepositoryConnection connection) {
		connection.hasStatement(null, null, null, true);
	}

	private static Set<Statement> inferAnew(RepositoryConnection connection) {
		RuleEngine engine = new RuleEngine(PieRuleSet.fromResource(OwlHorstRdf4jOptimizedConfig.RULE_SET));
		engine.load(triples(connection, false));
		return engine.getStatements();
	}

	private static Set<Statement> triples(RepositoryConnection connection, boolean includeInferred) {
		Set<Statement> triples = new HashSet<>();
		connection.getStatements(null, null, null, includeInferred).forEach(statement -> triples.add(RuleEngine.canonical(statement)));
		return triples;
	}

	private static IRI iri(String name) {
		return vf.createIRI(NS + name);
	}
}
