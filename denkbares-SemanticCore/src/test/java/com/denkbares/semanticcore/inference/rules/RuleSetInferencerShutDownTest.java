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

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.Test;

import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedConfig;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The inferencer releases its engine when it is shut down, also if the sail stays referenced, see
 * {@link RuleSetInferencer#shutDown()}.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 04.12.2026
 */
public class RuleSetInferencerShutDownTest {

	@Test
	public void shutDownReleasesEngine() {
		RuleSetInferencer inferencer = new RuleSetInferencer(new MemoryStore(), OwlHorstRdf4jOptimizedConfig.RULE_SET);
		SailRepository repository = new SailRepository(inferencer);
		repository.init();
		addAndCheckInference(repository);
		assertNotNull(inferencer.getEngine());
		assertTrue(inferencer.getEngine().size() > 0);

		repository.shutDown();
		assertNull(inferencer.getEngine());
		assertFalse(inferencer.isEngineValid());

		// initialized again, the inferencer works with a new engine
		repository.init();
		try {
			addAndCheckInference(repository);
		}
		finally {
			repository.shutDown();
		}
	}

	private static void addAndCheckInference(SailRepository repository) {
		try (RepositoryConnection connection = repository.getConnection()) {
			ValueFactory factory = connection.getValueFactory();
			IRI a = factory.createIRI("http://example.org/a");
			IRI b = factory.createIRI("http://example.org/B");
			IRI c = factory.createIRI("http://example.org/C");
			connection.add(a, RDF.TYPE, b);
			connection.add(b, RDFS.SUBCLASSOF, c);
			assertTrue(connection.hasStatement(a, RDF.TYPE, c, true));
		}
	}
}
