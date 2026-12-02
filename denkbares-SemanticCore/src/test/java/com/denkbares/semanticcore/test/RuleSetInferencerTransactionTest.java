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
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.repository.sail.SailRepositoryConnection;
import org.eclipse.rdf4j.sail.NotifyingSailConnection;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.SailConnectionListener;
import org.eclipse.rdf4j.sail.SailException;
import org.eclipse.rdf4j.sail.helpers.NotifyingSailWrapper;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnection;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnectionWrapper;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.Test;

import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedConfig;
import com.denkbares.semanticcore.inference.rules.PieRuleSet;
import com.denkbares.semanticcore.inference.rules.RuleEngine;
import com.denkbares.semanticcore.inference.rules.RuleSetInferencer;
import com.denkbares.semanticcore.inference.rules.RuleSetVerifier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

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
	private static final IRI A = iri("A"), B = iri("B"), C = iri("C"), X = iri("x"), CONTEXT = iri("context"), CONTEXT2 = iri("context2");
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
	 * A statement in several contexts, removed from one of them: the last reported change is a removal, but the
	 * statement is still explicit.
	 */
	@Test
	public void statementInSeveralContexts() {
		assertScenario("new: add in context, add in default graph, remove from default graph", c -> {
		}, c -> {
			c.add(BC, CONTEXT);
			c.add(BC);
			c.remove(BC, (Resource) null);
		});
		assertScenario("new: add in default graph, add in context, remove from context", c -> {
		}, c -> {
			c.add(BC);
			c.add(BC, CONTEXT);
			c.remove(BC, CONTEXT);
		});
		assertScenario("new: add in two contexts, remove from one", c -> {
		}, c -> {
			c.add(BC, CONTEXT, CONTEXT2);
			c.remove(BC, CONTEXT2);
		});
		assertScenario("existing in context: add in default graph, remove from context", c -> c.add(BC, CONTEXT), c -> {
			c.add(BC);
			c.remove(BC, CONTEXT);
		});
		assertScenario("existing in context: remove from it, add in default graph and other context, remove from default graph",
				c -> c.add(BC, CONTEXT), c -> {
					c.remove(BC, CONTEXT);
					c.add(BC);
					c.add(BC, CONTEXT2);
					c.remove(BC, (Resource) null);
				});
		assertScenario("existing in default graph and context: remove everywhere, add in context and default graph, remove from default graph",
				c -> {
					c.add(BC);
					c.add(BC, CONTEXT);
				}, c -> {
					c.remove(B, RDFS.SUBCLASSOF, C);
					c.add(BC, CONTEXT);
					c.add(BC);
					c.remove(BC, (Resource) null);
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
	 * one changes something. With snapshot isolation the second one works on the state before the first commit, so
	 * its changes are refused with a conflict; with the default isolation they are applied to the latest state.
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
					inOtherThread(() -> first.add(AB));
					boolean conflict = false;
					try {
						if (remove) second.remove(XA);
						else second.add(iri("y"), RDF.TYPE, A);
						second.commit();
					}
					catch (RepositoryException e) {
						conflict = true;
						second.rollback();
					}
					assertEquals(level + ", remove " + remove + ": conflict", level != IsolationLevels.SNAPSHOT_READ, conflict);
					assertEquals(level + ", remove " + remove, inferAnew(first), triples(first, true));
					// and both go on as usual
					second.add(iri("z2"), RDF.TYPE, A);
					assertEquals(level + ", remove " + remove + ", afterwards", inferAnew(first), triples(first, true));
				}
				finally {
					repository.shutDown();
				}
			}
		}
	}

	/**
	 * A transaction with snapshot isolation that begins after a commit, but before the inferred statements that are
	 * added after it (see {@link com.denkbares.semanticcore.inference.rules.RuleSetInferencerConnection}), does not see
	 * them; its changes are therefore refused as conflict, too.
	 */
	@Test
	public void snapshotBeginningBeforeTheDeferredStatements() {
		SailRepository repository = repository();
		try (RepositoryConnection first = repository.getConnection(); RepositoryConnection second = repository.getConnection()) {
			first.add(AB);
			first.add(XA);
			first.add(XB);
			NotifyingSailConnection sailConnection = (NotifyingSailConnection) ((SailRepositoryConnection) first).getSailConnection();
			boolean[] committing = { false };
			boolean[] begun = { false };
			sailConnection.addConnectionListener(new SailConnectionListener() {
				@Override
				public void statementAdded(Statement statement) {
					// the inferred statement added after the commit: begin a snapshot transaction right before it
					if (committing[0] && !begun[0] && statement.getSubject().equals(X) && statement.getObject().equals(B)) {
						begun[0] = true;
						second.begin(IsolationLevels.SNAPSHOT);
						read(second);
					}
				}

				@Override
				public void statementRemoved(Statement statement) {
				}
			});
			first.begin();
			first.remove(XB); // still derivable, so it is added again as inferred statement after the commit
			committing[0] = true;
			first.commit();
			committing[0] = false;
			assertTrue("the test did not reach the deferred statement", begun[0]);
			boolean conflict = false;
			try {
				second.remove(AB);
				second.commit();
			}
			catch (RepositoryException e) {
				conflict = true;
				second.rollback();
			}
			assertTrue("the snapshot transaction was not refused", conflict);
			assertEquals(inferAnew(first), triples(first, true));
		}
		finally {
			repository.shutDown();
		}
	}

	/**
	 * A failed commit leaves the transaction as it is, with the write lock: another writer waits until a further commit
	 * succeeds or a rollback ends the transaction, and the store is right afterwards in both cases.
	 */
	@Test
	public void failedCommit() throws Exception {
		for (boolean retry : List.of(true, false)) {
			FailingStore store = new FailingStore();
			RuleSetInferencer inferencer = new RuleSetInferencer(store, OwlHorstRdf4jOptimizedConfig.RULE_SET);
			SailRepository repository = new SailRepository(inferencer);
			repository.init();
			try (RepositoryConnection reader = repository.getConnection()) {
				reader.add(AB);
				reader.add(XA);
				reader.add(XB);
				AtomicReference<Throwable> failure = new AtomicReference<>();
				Thread writer = new Thread(() -> {
					try (RepositoryConnection connection = repository.getConnection()) {
						connection.add(iri("w"), RDF.TYPE, A);
					}
					catch (Throwable e) {
						failure.set(e);
					}
				});
				try (SailConnection connection = inferencer.getConnection()) {
					connection.begin();
					connection.removeStatements(X, RDF.TYPE, B); // still derivable: added as inferred statement after the commit
					connection.addStatement(iri("y"), RDF.TYPE, A);
					store.failNextCommit.set(true);
					try {
						connection.commit();
						fail("the commit did not fail");
					}
					catch (SailException expected) {
						// the transaction stays active
					}
					writer.start();
					writer.join(300);
					assertTrue("the other writer did not wait for the failed transaction", writer.isAlive());
					if (retry) connection.commit();
					else connection.rollback();
				}
				writer.join(10_000);
				assertFalse(writer.isAlive());
				if (failure.get() != null) throw new AssertionError(failure.get());
				String name = retry ? "commit again" : "rollback";
				assertEquals(name, inferAnew(reader), triples(reader, true));
				assertEquals(name, retry, reader.hasStatement(iri("y"), RDF.TYPE, A, false));
				assertEquals(name, !retry, reader.hasStatement(X, RDF.TYPE, B, false));
				assertTrue(name, reader.hasStatement(X, RDF.TYPE, B, true));
			}
			finally {
				repository.shutDown();
			}
		}
	}

	/**
	 * A memory store whose next commit fails once (before the store commits anything).
	 */
	private static final class FailingStore extends NotifyingSailWrapper {
		private final AtomicBoolean failNextCommit = new AtomicBoolean();

		private FailingStore() {
			super(new MemoryStore());
		}

		@Override
		public NotifyingSailConnection getConnection() throws SailException {
			return new InferencerConnectionWrapper((InferencerConnection) super.getConnection()) {
				@Override
				public void commit() throws SailException {
					if (failNextCommit.getAndSet(false)) throw new SailException("the commit fails (test)");
					super.commit();
				}
			};
		}
	}

	/**
	 * A transaction with snapshot isolation that only reads does not block writers.
	 */
	@Test
	public void readingSnapshotDoesNotBlockWriters() throws Exception {
		SailRepository repository = repository();
		try (RepositoryConnection reader = repository.getConnection(); RepositoryConnection writer = repository.getConnection()) {
			reader.begin(IsolationLevels.SNAPSHOT);
			read(reader);
			long start = System.currentTimeMillis();
			inOtherThread(() -> writer.add(AB));
			assertTrue(System.currentTimeMillis() - start < 5_000);
			reader.commit();
			assertEquals(inferAnew(writer), triples(writer, true));
		}
		finally {
			repository.shutDown();
		}
	}

	/**
	 * Runs the given action in another thread and waits for it (at most 10 s).
	 */
	private static void inOtherThread(Runnable action) throws InterruptedException {
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread thread = new Thread(() -> {
			try {
				action.run();
			}
			catch (Throwable e) {
				failure.set(e);
			}
		});
		thread.start();
		thread.join(10_000);
		assertFalse("the other thread is blocked", thread.isAlive());
		if (failure.get() != null) throw new AssertionError(failure.get());
	}

	/**
	 * A connection that commits nothing while another one writes is not verified after its commit (it would see the
	 * engine with the changes of the other one, which are not committed yet).
	 */
	@Test
	public void verificationOnlyForWritingTransactions() {
		System.setProperty(RuleSetVerifier.VERIFY_PROPERTY, "true");
		int failures = RuleSetVerifier.getFailures();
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
			assertEquals(failures, RuleSetVerifier.getFailures());
		}
		finally {
			repository.shutDown();
			System.clearProperty(RuleSetVerifier.VERIFY_PROPERTY);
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
		return RuleSetTestSupport.repository(OwlHorstRdf4jOptimizedConfig.RULE_SET);
	}

	private static void read(RepositoryConnection connection) {
		connection.hasStatement(null, null, null, true);
	}

	private static Set<Statement> inferAnew(RepositoryConnection connection) {
		return RuleSetTestSupport.inferAnew(connection, OwlHorstRdf4jOptimizedConfig.RULE_SET);
	}

	private static Set<Statement> triples(RepositoryConnection connection, boolean includeInferred) {
		return RuleSetTestSupport.triples(connection, includeInferred);
	}

	private static IRI iri(String name) {
		return vf.createIRI(NS + name);
	}
}
