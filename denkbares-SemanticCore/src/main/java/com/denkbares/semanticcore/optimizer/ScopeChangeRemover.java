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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.AbstractQueryModelNode;
import org.eclipse.rdf4j.query.algebra.BinaryTupleOperator;
import org.eclipse.rdf4j.query.algebra.Difference;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.LeftJoin;
import org.eclipse.rdf4j.query.algebra.Projection;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.UnaryTupleOperator;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;

/**
 * Removes the "new variable scope" marker that the SPARQL parser puts on every group graph pattern containing a BIND,
 * FILTER, OPTIONAL etc. RDF4J evaluates such a group on its own, without the bindings of the surrounding join, and
 * joins the results afterwards. For groups that are cheap only when joined with the outer bindings (e.g. one UNION
 * branch per status value, each with a {@code BIND("..." AS ?Status)}), this means scanning the whole store for every
 * branch. Without the marker, RDF4J passes the outer bindings into the group, which is also what GraphDB does.
 * <p>
 * Sub-selects keep their scope. A group also keeps its scope if a BIND inside it assigns a variable that the
 * surrounding patterns may already have bound, because RDF4J would then overwrite that binding instead of joining
 * on it.
 * <p>
 * The difference to strict SPARQL semantics: expressions inside the group (BIND, FILTER) see variables bound outside
 * the group. This is the behavior of GraphDB, which the KnowWE queries are written against.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class ScopeChangeRemover implements QueryOptimizer {

	@Override
	public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
		List<AbstractQueryModelNode> scopes = new ArrayList<>();
		tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			protected void meetNode(QueryModelNode node) {
				if (node instanceof AbstractQueryModelNode scoped && scoped.isVariableScopeChange()
						&& !(node instanceof Projection)) {
					scopes.add(scoped);
				}
				super.meetNode(node);
			}
		});

		// decide first, then change, so that every decision is made on the parsed query
		Set<String> givenBindings = bindings == null ? Collections.emptySet() : bindings.getBindingNames();
		List<AbstractQueryModelNode> removable = new ArrayList<>();
		for (AbstractQueryModelNode scope : scopes) {
			Set<String> assigned = getAssignedVariables(scope);
			if (assigned.isEmpty()) {
				removable.add(scope);
				continue;
			}
			Set<String> context = getContextVariables(scope);
			context.addAll(givenBindings);
			if (Collections.disjoint(assigned, context)) {
				removable.add(scope);
			}
		}
		for (AbstractQueryModelNode scope : removable) {
			scope.setVariableScopeChange(false);
		}
	}

	/**
	 * Returns the variables assigned by BIND (or other extensions) inside the given group, without looking into
	 * sub-selects.
	 */
	private static Set<String> getAssignedVariables(QueryModelNode group) {
		Set<String> assigned = new HashSet<>();
		group.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Projection node) {
				if (node != group) return; // sub-select, has its own scope
				super.meet(node);
			}

			@Override
			public void meet(ExtensionElem node) {
				assigned.add(node.getName());
				super.meet(node);
			}
		});
		return assigned;
	}

	/**
	 * Returns all variables that may already be bound when the given group is evaluated with the bindings of its
	 * surroundings: the variables of all join partners up to the enclosing (sub-)select. This is a superset, it does
	 * not depend on the join order chosen later.
	 */
	private static Set<String> getContextVariables(QueryModelNode group) {
		Set<String> context = new HashSet<>();
		QueryModelNode child = group;
		QueryModelNode parent = group.getParentNode();
		while (parent != null && !(parent instanceof Projection)) {
			if (parent instanceof Join join) {
				TupleExpr other = (join.getLeftArg() == child) ? join.getRightArg() : join.getLeftArg();
				context.addAll(other.getBindingNames());
			}
			else if (parent instanceof LeftJoin leftJoin) {
				if (leftJoin.getRightArg() == child) {
					context.addAll(leftJoin.getLeftArg().getBindingNames());
				}
			}
			else if (parent instanceof Difference difference) {
				if (difference.getRightArg() == child) {
					context.addAll(difference.getLeftArg().getBindingNames());
				}
			}
			else if (!(parent instanceof TupleExpr)) {
				// the group is part of an expression, e.g. FILTER EXISTS: it is evaluated with the bindings of the
				// tuple expression the expression belongs to
				QueryModelNode owner = parent.getParentNode();
				while (owner != null && !(owner instanceof TupleExpr)) {
					owner = owner.getParentNode();
				}
				if (owner instanceof UnaryTupleOperator unary) {
					context.addAll(unary.getArg().getBindingNames());
				}
				else if (owner instanceof BinaryTupleOperator binary) {
					context.addAll(binary.getLeftArg().getBindingNames());
					context.addAll(binary.getRightArg().getBindingNames());
				}
			}
			child = parent;
			parent = parent.getParentNode();
		}
		return context;
	}
}
