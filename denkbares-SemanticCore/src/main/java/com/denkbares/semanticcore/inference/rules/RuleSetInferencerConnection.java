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

import org.eclipse.rdf4j.common.iteration.Iterations;
import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.sail.SailConflictException;
import org.eclipse.rdf4j.sail.SailConnection;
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
 * another context. Clearing statements is reported statement by statement like any removal. If the engine does not
 * know the current state, it infers everything anew from the explicit statements.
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
 * For tests, every update can be compared with inferring everything anew, see {@link RuleSetVerifier}.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class RuleSetInferencerConnection extends InferencerConnectionWrapper implements SailConnectionListener {

	private static final Logger LOGGER = LoggerFactory.getLogger(RuleSetInferencerConnection.class);

	private final RuleSetInferencer sail;
	/**
	 * The triples (without context) whose explicit statements were changed since the last flush: true if the last
	 * change added the statement, false if it removed it.
	 */
	private final Map<Statement, Boolean> touched = new LinkedHashMap<>();
	/** the triples (without context) removed as explicit statements in the running transaction */
	private final Set<Statement> removedInTransaction = new HashSet<>();
	/** inferred statements to add after the commit, see the comment of this class */
	private final Set<Statement> deferred = new LinkedHashSet<>();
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
		touched.put(RuleEngine.canonical(statement), true);
	}

	@Override
	public void statementRemoved(Statement statement) {
		if (writingInferred) return;
		lock();
		Statement triple = RuleEngine.canonical(statement);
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
		boolean snapshot = level != null && level.isCompatibleWith(IsolationLevels.SNAPSHOT);
		snapshotVersion = snapshot ? sail.getCommittedVersion() : -1;
	}

	private void lock() {
		if (!locked) {
			sail.writeLock.lock();
			locked = true;
		}
	}

	@Override
	public void flushUpdates() throws SailException {
		super.flushUpdates();
		if (touched.isEmpty()) return;
		if (snapshotVersion >= 0 && snapshotVersion != sail.getCommittedVersion()) {
			throw new SailConflictException(
					"The inferred statements changed since this transaction began (snapshot isolation)");
		}
		Stopwatch stopwatch = new Stopwatch();
		engineChanged = true;
		writingInferred = true;
		try {
			if (sail.isEngineValid()) updateEngine(stopwatch);
			else inferAnew(stopwatch);
		}
		finally {
			writingInferred = false;
		}
		touched.clear();
		if (RuleSetVerifier.isActive()) RuleSetVerifier.verifyUpdate(sail.getEngine(), getWrappedConnection(), deferred);
		super.flushUpdates();
	}

	private void inferAnew(Stopwatch stopwatch) {
		List<Statement> explicit = explicitStatements(getWrappedConnection());
		List<Statement> inferred = sail.getEngine().load(explicit);
		getWrappedConnection().clearInferred();
		deferred.clear();
		addInferred(inferred);
		sail.setEngineValid(true);
		LOGGER.debug("Inferred {} statements from {} explicit statements in {}",
				inferred.size(), explicit.size(), stopwatch.getDisplay());
	}

	private void updateEngine(Stopwatch stopwatch) {
		RuleEngine engine = sail.getEngine();
		List<Statement> removed = new ArrayList<>();
		List<Statement> added = new ArrayList<>();
		for (Map.Entry<Statement, Boolean> entry : touched.entrySet()) {
			Statement triple = entry.getKey();
			// if the last change removed the triple, it may still (or now) be explicit in another context
			boolean explicit = entry.getValue() || isExplicitInStore(triple);
			boolean known = engine.isExplicit(triple);
			if (explicit && !known) added.add(triple);
			else if (!explicit && known) removed.add(triple);
		}

		RuleEngine.Update update = engine.update(removed, added);
		if (update.complete()) {
			getWrappedConnection().clearInferred();
			deferred.clear();
		}
		for (Statement statement : update.removed()) {
			getWrappedConnection().removeInferredStatement(statement.getSubject(), statement.getPredicate(),
					statement.getObject());
			deferred.remove(statement);
		}
		addInferred(update.added());
		LOGGER.debug("Removed {} and added {} explicit statements, removed {} and added {} inferred statements "
					 + "(deleted {}, derived again {}{}) in {}", removed.size(), added.size(), update.removed().size(),
				update.added().size(), update.overdeleted(), update.rederived(), update.complete() ? ", inferred anew" : "",
				stopwatch.getDisplay());
	}

	/**
	 * All explicit statements of the given connection.
	 */
	@SuppressWarnings("deprecation") // Iterations, for the iterations of the sail API of RDF4J 4.3
	static List<Statement> explicitStatements(SailConnection connection) {
		return Iterations.asList(connection.getStatements(null, null, null, false));
	}

	private boolean isExplicitInStore(Statement triple) {
		return getWrappedConnection().hasStatement(triple.getSubject(), triple.getPredicate(), triple.getObject(), false);
	}

	private void addInferred(List<Statement> statements) {
		for (Statement statement : statements) {
			if (removedInTransaction.contains(statement)) {
				deferred.add(statement);
			}
			else {
				addInferredToStore(statement);
			}
		}
	}

	private void addInferredToStore(Statement statement) {
		getWrappedConnection().addInferredStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
	}

	/**
	 * Commits the transaction. If the commit fails, the transaction stays as it is (RDF4J keeps it active), with the
	 * changes the engine took and the write lock, until a further commit succeeds or {@link #rollback()} or
	 * {@link #close()} ends it.
	 */
	@Override
	public void commit() throws SailException {
		super.commit();
		try {
			try {
				addDeferred();
			}
			finally {
				// only now: a transaction with snapshot isolation beginning before must see the change as conflict
				if (engineChanged) sail.committed();
			}
			// only for a transaction that changed something: others may commit while another one is writing
			if (engineChanged && RuleSetVerifier.isActive() && sail.isEngineValid()) {
				RuleSetVerifier.verifyCommitted(sail.getEngine(), getWrappedConnection());
			}
		}
		finally {
			endTransaction(true);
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
				addInferredToStore(statement);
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
			endTransaction(false);
		}
	}

	@Override
	public void close() throws SailException {
		try {
			super.close();
		}
		finally {
			endTransaction(false);
		}
	}

	/**
	 * Forgets the transaction and releases the write lock. If the engine took changes that were not committed, it does
	 * not know the state of the store any more.
	 */
	private void endTransaction(boolean committed) {
		if (engineChanged && !committed) sail.setEngineValid(false);
		engineChanged = false;
		touched.clear();
		removedInTransaction.clear();
		deferred.clear();
		snapshotVersion = -1;
		if (locked) {
			locked = false;
			sail.writeLock.unlock();
		}
	}
}
