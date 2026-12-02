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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.sail.SailConnection;
import org.eclipse.rdf4j.sail.SailException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks the incremental inference of the {@link RuleSetInferencer} against inferring everything anew, for tests:
 * with the system property <tt>semanticcore.ruleset.verify=true</tt>, every update of the engine is compared with an
 * engine that loads the explicit statements of the store anew (including the helper statements of the rule contexts),
 * and the statements of the store with the ones of the engine, inside the transaction and after the commit.
 * Differences are logged as errors ("RULESET-VERIFY FAILED") and counted in this JVM. It doubles the work of every
 * commit.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 02.12.2026
 */
public final class RuleSetVerifier {

	public static final String VERIFY_PROPERTY = "semanticcore.ruleset.verify";

	private static final Logger LOGGER = LoggerFactory.getLogger(RuleSetVerifier.class);
	private static final AtomicInteger verifications = new AtomicInteger();
	private static final AtomicInteger failures = new AtomicInteger();

	private RuleSetVerifier() {
	}

	static boolean isActive() {
		return Boolean.getBoolean(VERIFY_PROPERTY);
	}

	/**
	 * The number of checks in this JVM.
	 */
	public static int getVerifications() {
		return verifications.get();
	}

	/**
	 * The number of checks in this JVM that found a difference.
	 */
	public static int getFailures() {
		return failures.get();
	}

	/**
	 * Checks an update inside its transaction: the engine against an engine that loads the explicit statements anew,
	 * and the store against the engine. The given statements are still to be added to the store after the commit.
	 */
	static void verifyUpdate(RuleEngine engine, SailConnection connection, Collection<Statement> notStoredYet) {
		RuleEngine fresh = new RuleEngine(engine.getRuleSet());
		fresh.load(explicitStatements(connection));
		Set<Statement> expected = fresh.getStatements();
		Set<Statement> actual = engine.getStatements();
		Set<Statement> stored = storedStatements(connection);
		stored.addAll(notStoredYet);
		boolean engineEqual = expected.equals(actual);
		boolean helpersEqual = fresh.describeAllStatements().equals(engine.describeAllStatements());
		boolean storeEqual = expected.equals(stored);
		if (count(engineEqual && helpersEqual && storeEqual)) return;
		LOGGER.error("RULESET-VERIFY FAILED: engine {}, helper statements {}, store {}; missing in engine {}, "
					 + "too many in engine {}, missing in store {}, too many in store {}",
				engineEqual ? "ok" : "differs", helpersEqual ? "ok" : "differ", storeEqual ? "ok" : "differs",
				sample(expected, actual), sample(actual, expected), sample(expected, stored), sample(stored, expected));
	}

	/**
	 * Checks the committed statements of the store against the engine (some changes only show after the commit).
	 */
	static void verifyCommitted(RuleEngine engine, SailConnection connection) {
		Set<Statement> actual = engine.getStatements();
		Set<Statement> stored = storedStatements(connection);
		if (count(actual.equals(stored))) return;
		LOGGER.error("RULESET-VERIFY FAILED after commit: missing in store {}, too many in store {}",
				sample(actual, stored), sample(stored, actual));
	}

	private static boolean count(boolean ok) {
		verifications.incrementAndGet();
		if (!ok) failures.incrementAndGet();
		return ok;
	}

	static List<Statement> explicitStatements(SailConnection connection) {
		List<Statement> explicit = new ArrayList<>();
		try (CloseableIteration<? extends Statement, SailException> statements =
					 connection.getStatements(null, null, null, false)) {
			while (statements.hasNext()) explicit.add(statements.next());
		}
		return explicit;
	}

	private static Set<Statement> storedStatements(SailConnection connection) {
		Set<Statement> stored = new HashSet<>();
		try (CloseableIteration<? extends Statement, SailException> statements =
					 connection.getStatements(null, null, null, true)) {
			while (statements.hasNext()) stored.add(RuleEngine.canonical(statements.next()));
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
}
