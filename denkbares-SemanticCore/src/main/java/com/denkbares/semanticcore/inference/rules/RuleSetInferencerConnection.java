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
import java.util.List;

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.sail.SailConnectionListener;
import org.eclipse.rdf4j.sail.SailException;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnection;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnectionWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.denkbares.utils.Stopwatch;

/**
 * Connection of the {@link RuleSetInferencer}: collects the explicit statements added in a transaction and lets the
 * engine infer from them when the updates are flushed. If explicit statements were removed, or the engine does not
 * know the current state, it infers everything anew.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class RuleSetInferencerConnection extends InferencerConnectionWrapper implements SailConnectionListener {

	private static final Logger LOGGER = LoggerFactory.getLogger(RuleSetInferencerConnection.class);

	private final RuleSetInferencer sail;
	private final List<Statement> added = new ArrayList<>();
	private boolean removed = false;
	/** true while this connection writes inferred statements itself, which are not explicit changes */
	private boolean writingInferred = false;
	private boolean locked = false;
	/** true if the engine took changes of the running transaction */
	private boolean engineChanged = false;

	RuleSetInferencerConnection(RuleSetInferencer sail, InferencerConnection connection) {
		super(connection);
		this.sail = sail;
		connection.addConnectionListener(this);
	}

	@Override
	public void statementAdded(Statement statement) {
		if (writingInferred) return;
		lock();
		added.add(statement);
	}

	@Override
	public void statementRemoved(Statement statement) {
		if (writingInferred) return;
		lock();
		removed = true;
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
		if (!removed && added.isEmpty()) return;
		Stopwatch stopwatch = new Stopwatch();
		RuleEngine engine = sail.getEngine();
		engineChanged = true;
		if (removed || !sail.isEngineValid()) {
			List<Statement> explicit = new ArrayList<>();
			try (CloseableIteration<? extends Statement, SailException> statements =
						 getWrappedConnection().getStatements(null, null, null, false)) {
				while (statements.hasNext()) explicit.add(statements.next());
			}
			List<Statement> inferred = engine.load(explicit);
			writingInferred = true;
			try {
				getWrappedConnection().clearInferred();
				for (Statement statement : inferred) {
					getWrappedConnection().addInferredStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
				}
			}
			finally {
				writingInferred = false;
			}
			sail.setEngineValid(true);
			LOGGER.debug("Inferred {} statements from {} explicit statements in {}", inferred.size(), explicit.size(), stopwatch.getDisplay());
		}
		else {
			List<Statement> inferred = engine.add(added);
			writingInferred = true;
			try {
				for (Statement statement : inferred) {
					getWrappedConnection().addInferredStatement(statement.getSubject(), statement.getPredicate(), statement.getObject());
				}
			}
			finally {
				writingInferred = false;
			}
			LOGGER.debug("Inferred {} statements from {} added statements in {}", inferred.size(), added.size(), stopwatch.getDisplay());
		}
		added.clear();
		removed = false;
		super.flushUpdates();
	}

	@Override
	public void commit() throws SailException {
		try {
			super.commit();
			engineChanged = false;
		}
		finally {
			if (engineChanged) sail.setEngineValid(false);
			engineChanged = false;
			unlock();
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
			added.clear();
			removed = false;
			unlock();
		}
	}

	@Override
	public void close() throws SailException {
		try {
			super.close();
		}
		finally {
			if (locked) {
				if (engineChanged) sail.setEngineValid(false);
				added.clear();
				removed = false;
				unlock();
			}
		}
	}
}
