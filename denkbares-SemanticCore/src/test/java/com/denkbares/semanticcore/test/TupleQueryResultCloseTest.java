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

import java.io.File;
import java.io.IOException;
import java.util.List;

import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.junit.BeforeClass;
import org.junit.Test;

import com.denkbares.plugin.test.InitPluginManager;
import com.denkbares.semanticcore.RepositoryConnection;
import com.denkbares.semanticcore.SemanticCore;
import com.denkbares.semanticcore.TupleQueryResult;
import com.denkbares.semanticcore.config.OwlHorstRdf4jOptimizedConfig;
import com.denkbares.semanticcore.config.RdfRdf4jOptimizedConfig;
import com.denkbares.semanticcore.config.RdfsPlusRdf4jConfig;
import com.denkbares.semanticcore.config.RepositoryConfig;
import com.denkbares.semanticcore.config.RepositoryConfigs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Closing a result of {@link SemanticCore#sparqlSelect} that was not read to the end: RDF4J refuses to close the
 * connection of the query while the result is open, so the result has to be closed first.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 02.12.2026
 */
public class TupleQueryResultCloseTest {

	private static final ValueFactory vf = SimpleValueFactory.getInstance();

	@BeforeClass
	public static void initPlugins() throws IOException {
		InitPluginManager.init();
	}

	@Test
	public void closeResultNotReadToTheEnd() throws IOException {
		for (Class<? extends RepositoryConfig> config : List.of(OwlHorstRdf4jOptimizedConfig.class, RdfRdf4jOptimizedConfig.class,
				RdfsPlusRdf4jConfig.class)) {
			String key = "close-test-" + config.getSimpleName();
			SemanticCore core = SemanticCore.createInstance(key, RepositoryConfigs.get(config), new File("target/" + key));
			try {
				try (RepositoryConnection connection = core.getConnection()) {
					for (int i = 0; i < 20; i++) {
						connection.add(vf.createIRI("urn:x" + i), RDF.TYPE, vf.createIRI("urn:Thing"));
					}
				}
				TupleQueryResult result = core.sparqlSelect(List.of(), "SELECT ?x WHERE { ?x a <urn:Thing> }");
				assertTrue(key, result.hasNext());
				result.next();
				result.close();

				int rows = 0;
				try (TupleQueryResult again = core.sparqlSelect(List.of(), "SELECT ?x WHERE { ?x a <urn:Thing> }")) {
					while (again.hasNext()) {
						again.next();
						rows++;
					}
				}
				assertEquals(key, 20, rows);
			}
			finally {
				core.close();
			}
		}
	}
}
