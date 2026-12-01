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

package com.denkbares.semanticcore.optimizer;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.eclipse.rdf4j.model.vocabulary.XSD;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.And;
import org.eclipse.rdf4j.query.algebra.Exists;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.SameTerm;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.ValueConstant;
import org.eclipse.rdf4j.query.algebra.ValueExpr;
import org.eclipse.rdf4j.query.algebra.Var;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.SameTermFilterOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;

/**
 * Replaces the {@link SameTermFilterOptimizer} of RDF4J, which replaces a {@code FILTER (?x = <iri>)} (turned into
 * {@code sameTerm} by the {@code CompareOptimizer}) by an empty result if the group of the filter does not bind
 * {@code ?x}. Inside of (NOT) EXISTS, the variable may be bound outside: SPARQL evaluates EXISTS with the bindings of
 * the current solution substituted, so {@code ?x} has a value there. Example (TSM checks of the CBX wikis):
 * <pre>
 * ?item ssc:type ?type
 * FILTER NOT EXISTS { ?item ssc:subComponentOf/rdf:type ssc:Adapter . FILTER (?type = ssc:Wire) }
 * </pre>
 * RDF4J removed the inner part and returned every item, GraphDB and the SPARQL specification only those that are not
 * a wire of an adapter. Such filters are kept as they are and evaluated with the outer bindings at run time; all
 * others are optimized by RDF4J as before.
 * <p>
 * The bug is still in RDF4J 5.3.2 and fixed upstream by GH-6506 / PR #6520 (merged into main on 30.11.2026, milestone
 * 6.2.0). This class can be removed after an upgrade to a release that contains the fix.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class ExistsAwareSameTermFilterOptimizer implements QueryOptimizer {

	private static final ValueConstant TRUE = new ValueConstant(SimpleValueFactory.getInstance()
			.createLiteral("true", XSD.BOOLEAN));

	private final QueryOptimizer delegate = new SameTermFilterOptimizer();

	@Override
	public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
		// hide the conditions from RDF4J by wrapping them into an AND, then restore them
		Map<Filter, ValueExpr> hidden = new LinkedHashMap<>();
		tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Filter node) {
				super.meet(node);
				if (node.getCondition() instanceof SameTerm sameTerm && isInsideExists(node)
					&& (readsUnboundVariable(sameTerm.getLeftArg(), node) || readsUnboundVariable(sameTerm.getRightArg(), node))) {
					hidden.put(node, sameTerm);
				}
			}
		});
		hidden.forEach((filter, condition) -> filter.setCondition(new And(condition, TRUE.clone())));
		try {
			delegate.optimize(tupleExpr, dataset, bindings);
		}
		finally {
			hidden.forEach(Filter::setCondition);
		}
	}

	private static boolean readsUnboundVariable(ValueExpr expr, Filter filter) {
		if (!(expr instanceof Var var) || var.hasValue()) return false;
		Set<String> bound = filter.getArg().getBindingNames();
		return !bound.contains(var.getName());
	}

	private static boolean isInsideExists(QueryModelNode node) {
		for (QueryModelNode parent = node.getParentNode(); parent != null; parent = parent.getParentNode()) {
			if (parent instanceof Exists) return true;
		}
		return false;
	}
}
