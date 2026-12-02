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
import java.util.Set;

import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;

import com.denkbares.semanticcore.inference.rules.PieRuleSet;
import com.denkbares.semanticcore.inference.rules.RuleEngine;
import com.denkbares.semanticcore.inference.rules.RuleSetInferencer;

/**
 * Helpers of the tests of the rule set inferencer.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 02.12.2026
 */
final class RuleSetTestSupport {

	private RuleSetTestSupport() {
	}

	/**
	 * A new, initialized repository: a memory store with the inferencer for the given rule set.
	 */
	static SailRepository repository(String ruleSet) {
		SailRepository repository = new SailRepository(new RuleSetInferencer(new MemoryStore(), ruleSet));
		repository.init();
		return repository;
	}

	/**
	 * All statements inferring everything anew from the explicit statements of the repository gives, without context.
	 */
	static Set<Statement> inferAnew(RepositoryConnection connection, String ruleSet) {
		RuleEngine engine = new RuleEngine(PieRuleSet.fromResource(ruleSet));
		engine.load(triples(connection, false));
		return engine.getStatements();
	}

	/**
	 * The statements of the repository, without context, with canonical values.
	 */
	static Set<Statement> triples(RepositoryConnection connection, boolean includeInferred) {
		Set<Statement> triples = new HashSet<>();
		connection.getStatements(null, null, null, includeInferred)
				.forEach(statement -> triples.add(RuleEngine.canonical(statement)));
		return triples;
	}
}
