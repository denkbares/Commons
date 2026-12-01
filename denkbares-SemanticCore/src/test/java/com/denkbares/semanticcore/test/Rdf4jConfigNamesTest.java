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

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.util.Models;
import org.eclipse.rdf4j.model.util.Values;
import org.junit.BeforeClass;
import org.junit.Test;

import com.denkbares.plugin.test.InitPluginManager;
import com.denkbares.semanticcore.config.RepositoryConfig;
import com.denkbares.semanticcore.config.RepositoryConfigs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The RDF4J repository configs are also available under names with RDF4J instead of SESAME, with the same store
 * configuration.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class Rdf4jConfigNamesTest {

	@BeforeClass
	public static void init() throws IOException {
		InitPluginManager.init();
	}

	@Test
	public void rdf4jNamesCreateTheSameStoresAsTheSesameNames() {
		Map<String, String> rdf4jToSesame = Map.of(
				"RDF_RDF4J", "RDF_SESAME",
				"RDF_FS_RDF4J", "RDF_FS_SESAME",
				"RDFS_RDF4J", "RDFS_SESAME",
				"RDFS_PLUS_RDF4J", "RDFS_PLUS_SESAME");
		rdf4jToSesame.forEach((rdf4jName, sesameName) -> {
			RepositoryConfig rdf4j = RepositoryConfigs.get(rdf4jName);
			RepositoryConfig sesame = RepositoryConfigs.get(sesameName);
			assertNotNull(rdf4jName + " is not registered", rdf4j);
			assertNotNull(sesameName + " is not registered", sesame);
			assertEquals(rdf4jName, rdf4j.getName());
			assertTrue(rdf4jName + " should be a variant of " + sesameName, sesame.getClass().isInstance(rdf4j));
			assertTrue(rdf4jName + " should create the same store as " + sesameName,
					Models.isomorphic(export(sesame), export(rdf4j)));
		});
	}

	@Test
	public void optimizedRdf4jConfigsAreRegistered() {
		for (String name : new String[] { "RDF_RDF4J_OPTIMIZED", "RDFS_RDF4J_OPTIMIZED",
				"OWL_HORST_RDF4J_OPTIMIZED", "OWL_HORST_RDF4J_OPTIMIZED_WITH_PROPERTY_CHAINS" }) {
			RepositoryConfig config = RepositoryConfigs.get(name);
			assertNotNull(name + " is not registered", config);
			assertTrue(name + " should use the scope optimizer",
					export(config).toString().contains("ScopeOptimizingEvaluationStrategyFactory"));
		}
	}

	private static Model export(RepositoryConfig config) {
		Model model = new LinkedHashModel();
		config.createRepositoryConfig("test", "test", new HashMap<>()).export(model, Values.bnode("repository"));
		return model;
	}
}
