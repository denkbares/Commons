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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.sail.SailConflictException;
import org.eclipse.rdf4j.sail.SailConnectionListener;
import org.eclipse.rdf4j.sail.SailException;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnection;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnectionWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.utils.Stopwatch;

/**
 * Connection of the {@link RuleSetInferencer}: notes the triples whose explicit statements were added or removed in a
 * transaction and lets the engine update the inferred statements when the updates are flushed, see
 * {@link RuleEngine#update}. RDF4J may report the same change more than once (e.g. a second remove of the same
 * statement before the changes are flushed), so the changes do not cancel each other out. If the last reported change
 * of a triple added it, it is explicit now; if it removed it, the store decides, as the triple may still be explicit in
 * another context. If the engine does not know the current state, or the transaction cleared statements, it infers
 * everything anew from the explicit statements.
 * <p>
 * RDF4J's MemoryStore loses a statement that is removed as explicit statement and added as inferred statement in
 * the same transaction (in either order). Inferred statements whose triple was removed as explicit statement in the
 * running transaction are therefore added in a second transaction directly after the commit; until then they are
 * missing, also for the transaction itself.
 * <p>
 * With snapshot isolation ({@link IsolationLevels#SNAPSHOT}, {@link IsolationLevels#SERIALIZABLE}) a transaction
 * changes the state it began with, while the engine knows the latest committed state. If another transaction
 * committed changes after such a transaction began, its changes are refused with a {@link SailConflictException}
 * (first committer wins), the caller has to roll back and retry. The default {@link IsolationLevels#SNAPSHOT_READ}
 * reads the latest committed state and is not affected.
 * <p>
 * With the system property <tt>semanticcore.ruleset.verify=true</tt>, every update is compared with inferring
 * everything anew, and the store with the engine. Differences are logged as errors and counted, see
 * {@link RuleSetInferencer#getVerifyFailures()}. This is for tests, it doubles the work of every commit.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class RuleSetInferencerConnection extends InferencerConnectionWrapper implements SailConnectionListener {

	public static final String VERIFY_PROPERTY = "semanticcore.ruleset.verify";

	private static final Logger LOGGER = LoggerFactory.getLogger(RuleSetInferencerConnection.class);

	private final RuleSetInferencer sail;
	/** the triples (without context) whose explicit statements were changed since the last flush, true if the last
	 * change added the statement, false if it removed it */
	private final Map<Statement, Boolean> touched = new LinkedHashMap<>();
	/** the triples (without context) removed as explicit statements in the running transaction */
	private final Set<Statement> removedInTransaction = new HashSet<>();
	/** inferred statements to add after the commit, see the comment of this class */
	private final Set<Statement> deferred = new LinkedHashSet<>();
	/** true if statements were cleared (RDF4J reports them one by one to listeners, we infer anew nevertheless) */
	private boolean cleared = false;
	/** true while this connection writes inferred statements itself, which are not explicit changes */
	private boolean writingInferred = false;
	private boolean locked = false;
	/** true if the engine took changes of the running transaction */
	private boolean engineChanged = false;
	/** for a transaction with snapshot isolation: the committed version of the inferencer at its begin, else -1 */
	private long snapshotVersion = -1;

	RuleSetInferencerConnection(RuleSetInferencer sail, InferencerConnection connection) {
		super(connection);
		this.sail = sail;
		connection.addConnectionListener(this);
	}

	@Override
	public void statementAdded(Statement statement) {
		if (writingInferred) return;
		lock();
		touched.put(triple(statement), true);
	}

	@Override
	public void statementRemoved(Statement statement) {
		if (writingInferred) return;
		lock();
		Statement triple = triple(statement);
		touched.put(triple, false);
		removedInTransaction.add(triple);
	}

	@Override
	public void begin() throws SailException {
		super.begin();
		beganWith(sail.getDefaultIsolationLevel());
	}

	@Override
	public void begin(IsolationLevel level) throws SailException {
		super.begin(level);
		beganWith(level == null ? sail.getDefaultIsolationLevel() : level);
	}

	private void beganWith(IsolationLevel level) {
		snapshotVersion = level != null && level.isCompatibleWith(IsolationLevels.SNAPSHOT) ? sail.getCommittedVersion() : -1;
	}

	private static Statement triple(Statement statement) {
		return RuleEngine.canonical(statement);
	}

	@Override
	public void clear(Resource... contexts) throws SailException {
		lock();
		cleared = true;
		super.clear(contexts);
	}

	private void lock() {
		if (!locked) {
			sail.writeLock.lock();
			locked = true;
		}
	}

	private void unlock() {
		if (locked) {
			locked = false;
			sail.writeLock.unlock();
		}
	}

	@Override
	public void flushUpdates() throws SailException {
		super.flushUpdates();
		if (!cleared && touched.isEmpty()) return;
		if (snapshotVersion >= 0 && snapshotVersion != sail.getCommittedVersion()) {
			throw new SailConflictException("The inferred statements changed since this transaction with snapshot isolation began");
		}
		Stopwatch stopwatch = new Stopwatch();
		RuleEngine engine = sail.getEngine();
		engineChanged = true;
		writingInferred = true;
		try {
			if (cleared || !sail.isEngineValid()) {
				List<Statement> explicit = getExplicitStatements();
				List<Statement> inferred = engine.load(explicit);
				getWrappedConnection().clearInferred();
				deferred.clear();
				addInferred(inferred);
				sail.setEngineValid(true);
				LOGGER.debug("Inferred {} statements from {} explicit statements in {}", inferred.size(), explicit.size(), stopwatch.getDisplay());
			}
			else {
				// the net change of each touched triple (see the comment of this class)
				List<Statement> removedTriples = new ArrayList<>();
				List<Statement> addedTriples = new ArrayList<>();
				for (Map.Entry<Statement, Boolean> entry : touched.entrySet()) {
					Statement triple = entry.getKey();
					boolean known = engine.isExplicit(triple);
					// last change removed it: it may still (or now) be explicit in another context
					boolean explicit = entry.getValue()
									   || getWrappedConnection().hasStatement(triple.getSubject(), triple.getPredicate(), triple.getObject(), false);
					if (explicit && !known) addedTriples.add(triple);
					else if (!explicit && known) removedTriples.add(triple);
				}
				RuleEngine.Update update = engine.update(removedTriples, addedTriples);
				if (update.complete()) {
					getWrappedConnection().clearInferred();
					deferred.clear();
				}
				else {
					for (Statement statement : update.removed()) {
						getWrappedConnection().removeInferredStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
						deferred.remove(statement);
					}
				}
				addInferred(update.added());
				LOGGER.debug("Removed {} and added {} explicit statements, removed {} and added {} inferred statements "
							 + "(deleted {}, derived again {}{}) in {}", removedTriples.size(), addedTriples.size(), update.removed().size(),
						update.added().size(), update.overdeleted(), update.rederived(), update.complete() ? ", inferred anew" : "",
						stopwatch.getDisplay());
			}
		}
		finally {
			writingInferred = false;
		}
		touched.clear();
		cleared = false;
		if (Boolean.getBoolean(VERIFY_PROPERTY)) verify(engine);
		super.flushUpdates();
	}

	private void addInferred(List<Statement> statements) {
		for (Statement statement : statements) {
			if (removedInTransaction.contains(statement)) {
				deferred.add(statement);
			}
			else {
				getWrappedConnection().addInferredStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
			}
		}
	}

	private List<Statement> getExplicitStatements() {
		List<Statement> explicit = new ArrayList<>();
		try (CloseableIteration<? extends Statement, SailException> statements =
					 getWrappedConnection().getStatements(null, null, null, false)) {
			while (statements.hasNext()) explicit.add(statements.next());
		}
		return explicit;
	}

	/**
	 * Compares the engine with an engine that infers everything anew from the explicit statements of the store, and
	 * the statements of the store with the ones of the engine.
	 */
	private void verify(RuleEngine engine) {
		RuleEngine fresh = new RuleEngine(engine.getRuleSet());
		fresh.load(getExplicitStatements());
		Set<Statement> expected = fresh.getStatements();
		Set<Statement> actual = engine.getStatements();
		Set<Statement> stored = getStoredTriples();
		stored.addAll(deferred);
		boolean engineEqual = expected.equals(actual);
		boolean helpersEqual = fresh.describeAllStatements().equals(engine.describeAllStatements());
		boolean storeEqual = expected.equals(stored);
		if (engineEqual && helpersEqual && storeEqual) {
			sail.verified();
			return;
		}
		sail.verifyFailed();
		LOGGER.error("RULESET-VERIFY FAILED: engine {}, helper statements {}, store {}; missing in engine {}, "
					 + "too many in engine {}, missing in store {}, too many in store {}",
				engineEqual ? "ok" : "differs", helpersEqual ? "ok" : "differ", storeEqual ? "ok" : "differs",
				sample(expected, actual), sample(actual, expected), sample(expected, stored), sample(stored, expected));
	}

	/**
	 * Compares the committed statements of the store with the engine (some changes only show after the commit).
	 */
	private void verifyCommitted() {
		Set<Statement> actual = sail.getEngine().getStatements();
		Set<Statement> stored = getStoredTriples();
		if (actual.equals(stored)) {
			sail.verified();
			return;
		}
		sail.verifyFailed();
		LOGGER.error("RULESET-VERIFY FAILED after commit: missing in store {}, too many in store {}",
				sample(actual, stored), sample(stored, actual));
	}

	private Set<Statement> getStoredTriples() {
		Set<Statement> stored = new HashSet<>();
		try (CloseableIteration<? extends Statement, SailException> statements =
					 getWrappedConnection().getStatements(null, null, null, true)) {
			while (statements.hasNext()) {
				stored.add(RuleEngine.canonical(statements.next()));
			}
		}
		return stored;
	}

	private static String sample(Set<Statement> all, Set<Statement> without) {
		List<Statement> missing = new ArrayList<>();
		for (Statement statement : all) {
			if (!without.contains(statement)) missing.add(statement);
		}
		return missing.size() + " " + missing.subList(0, Math.min(5, missing.size()));
	}

	@Override
	public void commit() throws SailException {
		try {
			super.commit();
			boolean changed = engineChanged;
			engineChanged = false;
			if (changed) sail.committed();
			addDeferred();
			// only for a transaction that changed something: others may commit while another one is writing
			if (changed && Boolean.getBoolean(VERIFY_PROPERTY) && sail.isEngineValid()) verifyCommitted();
		}
		finally {
			if (engineChanged) sail.setEngineValid(false);
			engineChanged = false;
			removedInTransaction.clear();
			deferred.clear();
			snapshotVersion = -1;
			unlock();
		}
	}

	/**
	 * Adds the inferred statements whose triple was removed as explicit statement in the committed transaction, in a
	 * transaction of their own, see the comment of this class.
	 */
	private void addDeferred() {
		if (deferred.isEmpty()) return;
		boolean done = false;
		writingInferred = true;
		try {
			getWrappedConnection().begin();
			for (Statement statement : deferred) {
				getWrappedConnection().addInferredStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
			}
			getWrappedConnection().commit();
			done = true;
		}
		finally {
			writingInferred = false;
			if (!done) {
				// the store lacks statements the engine knows, the next change has to infer everything anew
				sail.setEngineValid(false);
				LOGGER.error("Could not add {} inferred statements after the commit", deferred.size());
				if (getWrappedConnection().isActive()) getWrappedConnection().rollback();
			}
		}
	}

	@Override
	public void rollback() throws SailException {
		try {
			super.rollback();
		}
		finally {
			// the engine may have taken changes that are not committed now
			if (engineChanged) sail.setEngineValid(false);
			engineChanged = false;
			touched.clear();
			removedInTransaction.clear();
			deferred.clear();
			cleared = false;
			snapshotVersion = -1;
			unlock();
		}
	}

	@Override
	public void close() throws SailException {
		try {
			super.close();
		}
		finally {
			snapshotVersion = -1;
			if (locked) {
				if (engineChanged) sail.setEngineValid(false);
				touched.clear();
				removedInTransaction.clear();
				deferred.clear();
				cleared = false;
				unlock();
			}
		}
	}
}
