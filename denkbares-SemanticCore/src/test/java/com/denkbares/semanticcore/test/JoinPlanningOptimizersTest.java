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

import java.util.ArrayList;
import java.util.List;

import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.QueryRoot;
import org.eclipse.rdf4j.query.algebra.StatementPattern;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.QueryJoinOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.impl.EmptyBindingSet;
import org.eclipse.rdf4j.query.parser.QueryParserUtil;
import org.junit.Test;

import com.denkbares.semanticcore.optimizer.BoundJoinReplanner;
import com.denkbares.semanticcore.optimizer.InnerBindRelocator;
import com.denkbares.semanticcore.optimizer.ScopeChangeRemover;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests the two optimizers of the optimized RDF4J configs that only change the planning, on the algebra of parsed
 * queries: {@link InnerBindRelocator} and {@link BoundJoinReplanner}. That the results stay the same is tested with
 * the configs in {@link ScopeOptimizedConfigTest}.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class JoinPlanningOptimizersTest {

	private static final String PREFIXES = """
			PREFIX ex: <http://example.org/>
			PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
			""";

	@Test
	public void bindBetweenPatternsIsMovedToTheEndOfItsGroup() {
		TupleExpr query = relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(CONCAT("[", ?l, "]") AS ?name)
					?p ex:ec ?ec . ?x ex:ec ?ec .
				}""");
		assertEquals(4, patternsBelowBind(query, "name"));
		assertEquals("no empty BIND node must stay behind", 1, count(query, Extension.class));
	}

	@Test
	public void bindIsPlacedBelowTheFiltersOfItsGroup() {
		TupleExpr query = relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(CONCAT("[", ?l, "]") AS ?name)
					?p ex:ec ?ec . ?x ex:ec ?ec .
					FILTER(?name != "[]")
				}""");
		assertEquals(4, patternsBelowBind(query, "name"));
		assertTrue(bind(query, "name").getParentNode() instanceof Filter);
		// a filter applies to its whole group, wherever it is written
		query = relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					FILTER(?name != "[]")
					BIND(CONCAT("[", ?l, "]") AS ?name)
					?x ex:ec ?ec .
				}""");
		assertEquals(3, patternsBelowBind(query, "name"));
		assertTrue(bind(query, "name").getParentNode() instanceof Filter);
	}

	@Test
	public void bindStaysIfItsVariableIsUsedAfterIt() {
		// by a pattern
		assertEquals(2, patternsBelowBind(relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(?l AS ?name)
					?y rdfs:label ?name . ?x ex:ec ?ec .
				}"""), "name"));
		// by a later BIND
		assertEquals(2, patternsBelowBind(relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(?l AS ?name)
					?x ex:ec ?ec .
					BIND(UCASE(?name) AS ?upper)
				}"""), "name"));
	}

	@Test
	public void bindStaysIfAnInputMayGetBoundAfterIt() {
		assertEquals(2, patternsBelowBind(relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance .
					OPTIONAL { ?x rdfs:label ?l }
					BIND(?l AS ?name)
					?y rdfs:label ?l .
				}"""), "name"));
	}

	@Test
	public void bindStaysIfAnotherPartOfTheGroupIsEvaluatedFirstByRdf4j() {
		// a group with a BIND
		assertEquals(2, patternsBelowBind(relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(?l AS ?name)
					{ ?x ex:ec ?ec . BIND(1 AS ?one) }
				}"""), "name"));
		// a BIND further down, in a UNION branch with patterns after it (the form of the KnowSEC overviews, where
		// such a BIND reads a variable of the patterns before the first BIND)
		assertEquals(2, patternsBelowBind(relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(?l AS ?name)
					{ ?x ex:ec ?ec . BIND(CONCAT("[", ?l, "]") AS ?shown) ?x ex:name ?n } UNION { ?x ex:name ?n }
				}"""), "name"));
		// a sub-select
		assertEquals(2, patternsBelowBind(relocateInnerBinds("""
				SELECT * WHERE {
					?x a ex:Substance ; rdfs:label ?l .
					BIND(?l AS ?name)
					{ SELECT ?x (COUNT(?ec) AS ?count) WHERE { ?x ex:ec ?ec } GROUP BY ?x }
				}"""), "name"));
	}

	@Test
	public void bindDoesNotLeaveItsGroup() {
		TupleExpr query = relocateInnerBinds("""
				SELECT * WHERE {
					?p a ex:Process .
					{ ?x a ex:Substance ; rdfs:label ?l . BIND(?l AS ?name) }
					?p ex:ec ?ec . ?x ex:ec ?ec .
				}""");
		assertEquals(2, patternsBelowBind(query, "name"));
	}

	/**
	 * The patterns of a group after a BIND group are planned by RDF4J as if nothing was bound; planned again with the
	 * variables of the BIND group, the group starts with the pattern of the bound variable.
	 */
	@Test
	public void groupAfterBindGroupIsPlannedWithItsVariablesBound() {
		TupleExpr query = parse("""
				SELECT * WHERE {
					?p a ex:Process .
					BIND(?p AS ?first)
					{ ?x a ex:Substance . ?x rdfs:label ?l . ?p ex:ec ?ec . ?x ex:ec ?ec . BIND("S" AS ?typ) }
				}""");
		new ScopeChangeRemover().optimize(query, null, EmptyBindingSet.getInstance());
		EvaluationStatistics statistics = new FixedStatistics();
		new QueryJoinOptimizer(statistics).optimize(query, null, EmptyBindingSet.getInstance());
		assertEquals(List.of("p type Process", "x type Substance"), patterns(query).subList(0, 2));
		new BoundJoinReplanner(statistics, false).optimize(query, null, EmptyBindingSet.getInstance());
		assertEquals(List.of("p type Process", "p ec ec", "x ec ec"), patterns(query).subList(0, 3));
		assertEquals(5, patterns(query).size());
	}

	/**
	 * The patterns after a UNION with BINDs (as the old search query of KnowSEC): planned again with the variables
	 * of the UNION bound.
	 */
	@Test
	public void patternsAfterUnionWithBindsArePlannedWithItsVariablesBound() {
		TupleExpr query = parse("""
				SELECT * WHERE {
					{ ?x ex:ec ?content . BIND(1 AS ?score) } UNION { ?x ex:name ?content . BIND(2 AS ?score) }
					?x a ?type . ?type rdfs:label ?typeLabel .
				}""");
		new ScopeChangeRemover().optimize(query, null, EmptyBindingSet.getInstance());
		EvaluationStatistics statistics = new FixedStatistics();
		new QueryJoinOptimizer(statistics).optimize(query, null, EmptyBindingSet.getInstance());
		new BoundJoinReplanner(statistics, false).optimize(query, null, EmptyBindingSet.getInstance());
		List<String> patterns = patterns(query);
		// in both branches of the union (RDF4J distributes the join): the type of the bound ?x before all labels
		assertTrue(patterns.toString(), patterns.indexOf("x type type") < patterns.indexOf("type label typeLabel"));
	}

	private static TupleExpr relocateInnerBinds(String query) {
		TupleExpr expr = parse(query);
		new InnerBindRelocator().optimize(expr, null, EmptyBindingSet.getInstance());
		return expr;
	}

	private static TupleExpr parse(String query) {
		return new QueryRoot(QueryParserUtil.parseTupleQuery(QueryLanguage.SPARQL, PREFIXES + query, null).getTupleExpr());
	}

	private static Extension bind(TupleExpr query, String target) {
		List<Extension> found = new ArrayList<>();
		query.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(ExtensionElem node) {
				if (node.getName().equals(target)) found.add((Extension) node.getParentNode());
				super.meet(node);
			}
		});
		assertEquals("BIND of ?" + target, 1, found.size());
		return found.get(0);
	}

	/**
	 * The number of triple patterns that are evaluated before the BIND of the given variable.
	 */
	private static int patternsBelowBind(TupleExpr query, String target) {
		return patterns(bind(query, target).getArg()).size();
	}

	private static int count(TupleExpr query, Class<?> nodeType) {
		int[] count = { 0 };
		query.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			protected void meetNode(org.eclipse.rdf4j.query.algebra.QueryModelNode node) {
				if (nodeType.isInstance(node)) count[0]++;
				super.meetNode(node);
			}
		});
		return count[0];
	}

	/**
	 * The triple patterns of the query in the order of their evaluation, as "subject predicate object".
	 */
	private static List<String> patterns(TupleExpr query) {
		List<String> patterns = new ArrayList<>();
		query.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(StatementPattern node) {
				patterns.add(name(node.getSubjectVar()) + " " + name(node.getPredicateVar()) + " " + name(node.getObjectVar()));
			}
		});
		return patterns;
	}

	private static String name(Var var) {
		if (!var.hasValue()) return var.getName();
		return var.getValue().stringValue().replaceAll(".*[#/]", "");
	}

	/**
	 * Cardinalities like in a KnowSEC wiki: few processes, many substances, more labels.
	 */
	private static class FixedStatistics extends EvaluationStatistics {
		@Override
		public double getCardinality(TupleExpr expr) {
			if (expr instanceof StatementPattern pattern) {
				String predicate = name(pattern.getPredicateVar());
				if (predicate.equals("type")) {
					if (!pattern.getObjectVar().hasValue()) return 8000;
					return name(pattern.getObjectVar()).equals("Process") ? 200 : 2000;
				}
				if (predicate.equals("label")) return 6000;
				return 3000;
			}
			return super.getCardinality(expr);
		}
	}
}
