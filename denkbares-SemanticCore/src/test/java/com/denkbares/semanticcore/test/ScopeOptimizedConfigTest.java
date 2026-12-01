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
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.eclipse.rdf4j.model.util.Values;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.query.algebra.ArbitraryLengthPath;
import org.eclipse.rdf4j.query.algebra.StatementPattern;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.explanation.Explanation;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.denkbares.plugin.test.InitPluginManager;
import com.denkbares.semanticcore.SemanticCore;
import com.denkbares.semanticcore.config.RdfConfig;
import com.denkbares.semanticcore.config.RdfRdf4jOptimizedConfig;
import com.denkbares.semanticcore.config.RdfsConfig;
import com.denkbares.semanticcore.config.RdfsRdf4jOptimizedConfig;
import com.denkbares.semanticcore.config.RepositoryConfigs;
import com.denkbares.semanticcore.optimizer.PathAwareEvaluationStatistics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests the RDF4J repository configs RDF_RDF4J_OPTIMIZED and RDFS_RDF4J_OPTIMIZED: the scope optimizer must be
 * active (BIND groups are evaluated with the outer bindings) and must not change any query result compared to the
 * unoptimized configs.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class ScopeOptimizedConfigTest {

	private static final String DATA = """
			@prefix ex: <http://example.org/> .
			@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
			ex:Process rdfs:subClassOf ex:Thing .
			ex:status rdfs:label "Status" .
			ex:year rdfs:label "Jahr" .
			ex:p1 a ex:Process ; rdfs:label "P1" ; ex:number 2 ; ex:hasSession ex:s1 .
			ex:s1 ex:hasFact ex:f1, ex:f1y .
			ex:f1 ex:object ex:status ; ex:value "Läuft" .
			ex:f1y ex:object ex:year ; ex:value "2025" .
			ex:p2 a ex:Process ; rdfs:label "P2" ; ex:number 1 ; ex:hasSession ex:s2 .
			ex:s2 ex:hasFact ex:f2 .
			ex:f2 ex:object ex:status ; ex:value "Geplant" .
			ex:p3 a ex:Process ; rdfs:label "P3" ; ex:hasSession ex:s3 .
			ex:g1 a ex:Group ; ex:includes ex:g2, ex:p1 .
			ex:g2 a ex:Group ; ex:includes ex:p2 .
			""";

	private static final String PREFIXES = """
			PREFIX ex: <http://example.org/>
			PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
			""";

	/**
	 * The pattern of the KnowSEC process overviews: one UNION branch per status, each with a BIND.
	 */
	private static final String STATUS_UNION = PREFIXES + """
			SELECT ?Process ?Status WHERE {
				?Process a ex:Process ; ex:hasSession ?Session .
				{ ?Session ex:hasFact ?F . ?F ex:object/rdfs:label "Status" . ?F ex:value "Läuft" . BIND("Läuft" AS ?Status) }
				UNION
				{ ?Session ex:hasFact ?F . ?F ex:object/rdfs:label "Status" . ?F ex:value "Geplant" . BIND("Geplant" AS ?Status) }
			}""";

	/**
	 * The BIND assigns a variable that is already bound outside the group. The group must keep its scope, otherwise
	 * RDF4J overwrites ?x instead of joining on it (strict result: only p2 has number 1).
	 */
	private static final String BIND_OF_OUTER_VARIABLE = PREFIXES + """
			SELECT ?p ?x WHERE {
				?p ex:number ?x .
				{ ?p ex:hasSession ?s . BIND(1 AS ?x) }
			}""";

	private static final List<String> QUERIES = List.of(
			STATUS_UNION,
			BIND_OF_OUTER_VARIABLE,
			// OPTIONAL group with BIND
			PREFIXES + """
					SELECT ?p ?Jahr WHERE {
						?p a ex:Process ; ex:hasSession ?s .
						OPTIONAL { ?s ex:hasFact ?f . ?f ex:object ex:year ; ex:value ?v . BIND(CONCAT("Jahr: ", ?v) AS ?Jahr) }
					}""",
			// MINUS with BIND
			PREFIXES + """
					SELECT ?p WHERE {
						?p a ex:Process .
						MINUS { ?p ex:number ?n . BIND(?n AS ?m) FILTER(?m > 1) }
					}""",
			// FILTER EXISTS with a group containing BIND
			PREFIXES + """
					SELECT ?p WHERE {
						?p a ex:Process ; ex:hasSession ?s .
						FILTER EXISTS { { ?s ex:hasFact ?f . BIND(?f AS ?g) } }
					}""",
			// sub-select with aggregate joined to the outer pattern
			PREFIXES + """
					SELECT ?p ?count WHERE {
						?p a ex:Process .
						{ SELECT ?p (COUNT(?f) AS ?count) WHERE { ?p ex:hasSession ?s . ?s ex:hasFact ?f . BIND(1 AS ?one) } GROUP BY ?p }
					}""",
			// nested unions with BIND on different levels
			PREFIXES + """
					SELECT ?p ?a ?b WHERE {
						?p a ex:Process .
						{ ?p ex:number ?n . BIND("number" AS ?a) { BIND("x" AS ?b) } UNION { BIND("y" AS ?b) } }
						UNION
						{ ?p ex:hasSession ?s . BIND("session" AS ?a) }
					}""",
			// arbitrary length paths, bound at one end
			PREFIXES + """
					SELECT ?g ?p ?label WHERE {
						?g a ex:Group .
						?g ex:includes+ ?p .
						?p a ex:Process ; rdfs:label ?label ; ex:hasSession ?s .
					}""",
			PREFIXES + """
					SELECT ?p ?g WHERE {
						?p a ex:Process .
						OPTIONAL { ?g ex:includes* ?p . ?g a ex:Group }
					}""");

	private static SemanticCore rdf;
	private static SemanticCore rdfOptimized;
	private static SemanticCore rdfs;
	private static SemanticCore rdfsOptimized;

	@BeforeClass
	public static void init() throws IOException {
		InitPluginManager.init();
		rdf = createCore("ScopeTestRdf", RdfConfig.class);
		rdfOptimized = createCore("ScopeTestRdfOptimized", RdfRdf4jOptimizedConfig.class);
		rdfs = createCore("ScopeTestRdfs", RdfsConfig.class);
		rdfsOptimized = createCore("ScopeTestRdfsOptimized", RdfsRdf4jOptimizedConfig.class);
	}

	private static SemanticCore createCore(String key, Class<? extends com.denkbares.semanticcore.config.RepositoryConfig> config) throws IOException {
		SemanticCore core = SemanticCore.createInstance(key, RepositoryConfigs.get(config), new File("target/" + key));
		core.addData(new StringReader(DATA), RDFFormat.TURTLE);
		return core;
	}

	@AfterClass
	public static void tearDown() {
		for (SemanticCore core : List.of(rdf, rdfOptimized, rdfs, rdfsOptimized)) {
			if (core != null) core.close();
		}
	}

	@Test
	public void configsAreRegisteredByName() {
		assertSame(RepositoryConfigs.get(RdfRdf4jOptimizedConfig.class), RepositoryConfigs.get("RDF_RDF4J_OPTIMIZED"));
		assertSame(RepositoryConfigs.get(RdfsRdf4jOptimizedConfig.class), RepositoryConfigs.get("RDFS_RDF4J_OPTIMIZED"));
		assertSame(RepositoryConfigs.get(RdfRdf4jOptimizedConfig.class), RepositoryConfigs.find("RDF_RDF4J_OPTIMIZED"));
	}

	@Test
	public void optimizerIsActive() {
		assertTrue("unoptimized RDF4J evaluates BIND groups in their own scope",
				explain(rdf, STATUS_UNION).contains("Extension (new scope)"));
		assertFalse(explain(rdfOptimized, STATUS_UNION).contains("new scope"));
		assertFalse(explain(rdfsOptimized, STATUS_UNION).contains("new scope"));
	}

	@Test
	public void groupBindingAnOuterVariableKeepsItsScope() {
		assertTrue(explain(rdfOptimized, BIND_OF_OUTER_VARIABLE).contains("new scope"));
		assertEquals(List.of("p=http://example.org/p2 x=\"1\"^^<http://www.w3.org/2001/XMLSchema#integer>"),
				select(rdfOptimized, BIND_OF_OUTER_VARIABLE));
	}

	@Test
	public void sameResultsAsUnoptimized() {
		for (String query : QUERIES) {
			List<String> expected = select(rdf, query);
			assertEquals(query, expected, select(rdfOptimized, query));
			assertEquals(query, expected, select(rdfs, query));
			assertEquals(query, expected, select(rdfsOptimized, query));
		}
		assertEquals(List.of("Process=http://example.org/p1 Status=\"Läuft\"", "Process=http://example.org/p2 Status=\"Geplant\""),
				select(rdfOptimized, STATUS_UNION));
	}

	/**
	 * A BIND before the pattern binding its input: strict SPARQL (unoptimized RDF4J) leaves the target empty, GraphDB
	 * and the optimized configs bind it after the input, without changing anything else.
	 */
	@Test
	public void bindBeforeItsInputIsEvaluatedAfterIt() {
		String query = PREFIXES + """
				SELECT ?p ?name ?other WHERE {
					?p a ex:Process .
					BIND(?label AS ?name)
					BIND("x" AS ?other)
					?p rdfs:label ?label .
				}""";
		List<String> expected = List.of(
				"p=http://example.org/p1 name=\"P1\" other=\"x\"",
				"p=http://example.org/p2 name=\"P2\" other=\"x\"",
				"p=http://example.org/p3 name=\"P3\" other=\"x\"");
		assertEquals(expected, select(rdfOptimized, query));
		assertEquals(expected, select(rdfsOptimized, query));
		assertTrue(select(rdf, query).stream().noneMatch(row -> row.contains("name=")));
		// a BIND whose target is bound elsewhere in the group stays where it is
		String conflicting = PREFIXES + """
				SELECT ?p ?label WHERE {
					?p a ex:Process .
					BIND(?n AS ?label)
					?p rdfs:label ?label .
					?p ex:number ?n .
				}""";
		assertEquals(select(rdf, conflicting), select(rdfOptimized, conflicting));
	}

	@Test
	public void pathsAreEstimatedByTheirPredicate() {
		EvaluationStatistics statistics = new EvaluationStatistics();
		StatementPattern anyPredicate = new StatementPattern(new Var("a"), new Var("p"), new Var("b"));
		StatementPattern includes = new StatementPattern(new Var("a"),
				new Var("const", Values.iri("http://example.org/includes"), true, true), new Var("b"));
		ArbitraryLengthPath path = new ArbitraryLengthPath(new Var("a"), includes.clone(), new Var("b"), 1);
		double unchanged = statistics.getCardinality(path);
		double pathAware = new PathAwareEvaluationStatistics(statistics).getCardinality(path);
		assertEquals(2 * statistics.getCardinality(anyPredicate), unchanged, 0.001);
		assertEquals(2 * statistics.getCardinality(includes), pathAware, 0.001);
		assertTrue(pathAware < unchanged);
	}

	@Test
	public void rdfsReasoningStillWorks() {
		String query = PREFIXES + "SELECT ?x WHERE { ?x a ex:Thing }";
		assertEquals(3, select(rdfsOptimized, query).size());
		assertEquals(0, select(rdfOptimized, query).size());
	}

	private static List<String> select(SemanticCore core, String query) {
		List<String> rows = new ArrayList<>();
		try (RepositoryConnection connection = core.getConnection()) {
			TupleQuery tupleQuery = connection.prepareTupleQuery(QueryLanguage.SPARQL, query);
			try (TupleQueryResult result = tupleQuery.evaluate()) {
				List<String> names = result.getBindingNames();
				while (result.hasNext()) {
					BindingSet bindings = result.next();
					List<String> cells = new ArrayList<>();
					for (String name : names) {
						if (bindings.hasBinding(name)) cells.add(name + "=" + bindings.getValue(name));
					}
					rows.add(String.join(" ", cells));
				}
			}
		}
		Collections.sort(rows);
		return rows;
	}

	private static String explain(SemanticCore core, String query) {
		try (RepositoryConnection connection = core.getConnection()) {
			String plan = connection.prepareTupleQuery(QueryLanguage.SPARQL, query)
					.explain(Explanation.Level.Optimized)
					.toString();
			assertNotNull(plan);
			return plan;
		}
	}
}
