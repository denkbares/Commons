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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.BindingSetAssignment;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.LeftJoin;
import org.eclipse.rdf4j.query.algebra.SingletonSet;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.QueryJoinOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.algebra.helpers.TupleExprs;

/**
 * Second planning pass after the {@link QueryJoinOptimizer} of RDF4J, for the join arguments it plans with too few
 * bound variables.
 * <p>
 * RDF4J puts the arguments of a join that contain a BIND or are a sub-select first ("priority" arguments), in the
 * order of the query, followed by the other arguments ordered by cost. It plans the inside of every priority argument,
 * and the order of the other arguments, with the variables bound when the join is entered, as if the priority
 * arguments did not bind anything. At evaluation time, each argument does get the bindings of all arguments before
 * it (unless it has a scope of its own, which the {@link ScopeChangeRemover} removes from most groups). A group like
 * <pre>
 * { ?Substance a lns:Substance ; rdfs:label ?Label . ?Process lns:ec ?EC . ?Substance lns:ec ?EC . BIND(... AS ?Name) }
 * </pre>
 * after a BIND group binding {@code ?Process} is then planned to start with all substances, although the process is
 * known.
 * <p>
 * This pass walks the planned query with the variables that are bound at evaluation time, and lets RDF4J plan those
 * arguments again that follow priority arguments, now with the right bound variables. Only the order within joins
 * changes, with the rules of RDF4J itself (BINDs and sub-selects stay first), so the results stay the same.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class BoundJoinReplanner implements QueryOptimizer {

	private final QueryJoinOptimizer joinOptimizer;

	public BoundJoinReplanner(EvaluationStatistics statistics, boolean trackResultSize) {
		this.joinOptimizer = new QueryJoinOptimizer(statistics, trackResultSize);
	}

	@Override
	public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
		tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {

			/**
			 * The variables bound when the visited node is evaluated, in addition to the ones the query is entered with.
			 */
			private Set<String> bound = new HashSet<>();

			@Override
			public void meet(Join join) {
				join.getLeftArg().visit(this);
				TupleExpr right = join.getRightArg();
				if (isEvaluatedOnItsOwn(right)) {
					right.visit(this);
					return;
				}
				Set<String> outer = bound;
				bound = new HashSet<>(outer);
				bound.addAll(join.getLeftArg().getBindingNames());
				try {
					if (isPriorityPart(join.getLeftArg()) && bound.size() > outer.size()) {
						right = plan(right, bound, dataset, bindings);
					}
					right.visit(this);
				}
				finally {
					bound = outer;
				}
			}

			@Override
			public void meet(LeftJoin leftJoin) {
				// RDF4J plans the right side with the variables of the left side already, this is only to pass them on
				leftJoin.getLeftArg().visit(this);
				Set<String> outer = bound;
				bound = new HashSet<>(outer);
				bound.addAll(leftJoin.getLeftArg().getBindingNames());
				try {
					leftJoin.getRightArg().visit(this);
					if (leftJoin.hasCondition()) leftJoin.getCondition().visit(this);
				}
				finally {
					bound = outer;
				}
			}
		});
	}

	/**
	 * A join argument that RDF4J evaluates without the bindings of the arguments before it (and joins by hash).
	 */
	private static boolean isEvaluatedOnItsOwn(TupleExpr joinArgument) {
		return TupleExprs.isVariableScopeChange(joinArgument) || TupleExprs.containsSubquery(joinArgument);
	}

	/**
	 * The left side of a join as built by the QueryJoinOptimizer is either a single argument or the join of all
	 * priority arguments (left-deep, while the other arguments are joined right-deep). So it is, or ends with, a
	 * priority argument if it is a join itself, contains a BIND or is a sub-select.
	 */
	private static boolean isPriorityPart(TupleExpr left) {
		return left instanceof Join || TupleExprs.containsExtension(left) || TupleExprs.containsSubquery(left);
	}

	/**
	 * Lets RDF4J plan the given part of the query again, with the given variables bound: as the right side of an
	 * OPTIONAL, whose left side binds exactly these variables, which is the one place where the QueryJoinOptimizer
	 * takes bound variables from. Returns the planned part, which has replaced the given one in the query.
	 */
	private TupleExpr plan(TupleExpr expr, Set<String> bound, Dataset dataset, BindingSet bindings) {
		SingletonSet placeholder = new SingletonSet();
		expr.replaceWith(placeholder);
		BindingSetAssignment boundVariables = new BindingSetAssignment();
		boundVariables.setBindingNames(bound);
		boundVariables.setBindingSets(List.of());
		LeftJoin frame = new LeftJoin(boundVariables, expr);
		joinOptimizer.optimize(frame, dataset, bindings);
		TupleExpr planned = frame.getRightArg();
		placeholder.replaceWith(planned);
		return planned;
	}
}
