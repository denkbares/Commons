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

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import org.eclipse.rdf4j.sail.NotifyingSail;
import org.eclipse.rdf4j.sail.SailException;
import org.eclipse.rdf4j.sail.helpers.NotifyingSailWrapper;
import org.eclipse.rdf4j.sail.inferencer.InferencerConnection;

/**
 * Forward chaining inferencer for RDF4J with a rule set in the .pie format of GraphDB (see {@link PieRuleSet}), e.g.
 * OWL-Horst. The inferred statements are materialized in the underlying store as inferred statements. Adding and
 * removing statements is incremental, see {@link RuleEngine#update}.
 * <p>
 * Write transactions are serialized, as the {@link RuleEngine} keeps the closure of the committed state.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class RuleSetInferencer extends NotifyingSailWrapper {

	private final String ruleSetResource;
	private RuleEngine engine;
	/** false, if the engine does not know the committed statements, e.g. after a rollback */
	private volatile boolean engineValid = false;
	final ReentrantLock writeLock = new ReentrantLock(true);

	public RuleSetInferencer(String ruleSetResource) {
		this.ruleSetResource = ruleSetResource;
	}

	public RuleSetInferencer(NotifyingSail baseSail, String ruleSetResource) {
		super(baseSail);
		this.ruleSetResource = ruleSetResource;
	}

	public String getRuleSetResource() {
		return ruleSetResource;
	}

	@Override
	public void init() throws SailException {
		super.init();
		engine = new RuleEngine(PieRuleSet.fromResource(ruleSetResource));
		engineValid = false;
	}

	@Override
	public RuleSetInferencerConnection getConnection() throws SailException {
		InferencerConnection connection = (InferencerConnection) super.getConnection();
		return new RuleSetInferencerConnection(this, connection);
	}

	RuleEngine getEngine() {
		return engine;
	}

	boolean isEngineValid() {
		return engineValid;
	}

	void setEngineValid(boolean engineValid) {
		this.engineValid = engineValid;
	}

	/** counts the committed transactions that changed the inferred statements */
	private final AtomicLong committedVersion = new AtomicLong();

	long getCommittedVersion() {
		return committedVersion.get();
	}

	void committed() {
		committedVersion.incrementAndGet();
	}

	private static final AtomicInteger verifications = new AtomicInteger();
	private static final AtomicInteger verifyFailures = new AtomicInteger();

	static void verified() {
		verifications.incrementAndGet();
	}

	static void verifyFailed() {
		verifications.incrementAndGet();
		verifyFailures.incrementAndGet();
	}

	/**
	 * The number of updates compared with inferring everything anew in this JVM, see
	 * {@link RuleSetInferencerConnection#VERIFY_PROPERTY}.
	 */
	public static int getVerifications() {
		return verifications.get();
	}

	/**
	 * The number of updates that differed from inferring everything anew in this JVM, see
	 * {@link RuleSetInferencerConnection#VERIFY_PROPERTY}.
	 */
	public static int getVerifyFailures() {
		return verifyFailures.get();
	}
}
