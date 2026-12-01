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
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.LeftJoin;
import org.eclipse.rdf4j.query.algebra.Projection;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.UnaryTupleOperator;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.algebra.helpers.collectors.VarNameCollector;

/**
 * Removes the "new variable scope" marker that the SPARQL parser puts on every group graph pattern containing a BIND,
 * FILTER, OPTIONAL etc. RDF4J evaluates such a group on its own, without the bindings of the surrounding join, and
 * joins the results afterwards. For groups that are cheap only when joined with the outer bindings (e.g. one UNION
 * branch per status value, each with a {@code BIND("..." AS ?Status)}), this means scanning the whole store for every
 * branch. Without the marker, RDF4J passes the outer bindings into the group, which is also what GraphDB does.
 * <p>
 * Sub-selects keep their scope. A group also keeps its scope
 * <ul>
 * <li>if a BIND inside it assigns a variable that the surrounding patterns may already have bound, because RDF4J
 * would then overwrite that binding instead of joining on it,</li>
 * <li>if a MINUS inside it reads a variable that is bound only outside of it: with the outer bindings RDF4J subtracts
 * only the matches for that value, without them all matches, so the result would depend on the join order chosen from
 * the statistics. Such a MINUS is additionally wrapped into an empty BIND node with a scope of its own: RDF4J drops
 * the scope of a group that is a plain join and does not isolate a scoped group in the middle of a join, but it
 * always evaluates BIND nodes first. The result is the one of strict SPARQL for any data, also where plain RDF4J
 * depends on the join order. GraphDB always subtracts with the outer bindings; this is not reproduced.</li>
 * </ul>
 * Effect on results, compared to plain RDF4J: an OPTIONAL in a group that binds a variable also bound outside is
 * joined correctly (the hash join of plain RDF4J loses the rows without match). A BIND in a group may see variables
 * bound outside of it, if RDF4J happens to evaluate the group after them; GraphDB always does, see
 * {@link UnboundBindRelocator} for the cases made reliable. FILTER, bound() and (NOT) EXISTS in a group do not see
 * outer variables, with or without scope, because RDF4J restricts their bindings to the group; GraphDB does.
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
		List<Difference> scopedDifferences = new ArrayList<>();
		for (AbstractQueryModelNode scope : scopes) {
			Set<String> assigned = new HashSet<>();
			List<Difference> differences = new ArrayList<>();
			collectAssignedVariablesAndDifferences(scope, assigned, differences);
			if (assigned.isEmpty() && differences.isEmpty()) {
				removable.add(scope);
				continue;
			}
			Set<String> context = getContextVariables(scope);
			// the given bindings do not count for MINUS: they get into every part of the query anyway
			if (differences.stream().anyMatch(difference -> readsVariableBoundOnlyOutside(difference, context))) continue;
			context.addAll(givenBindings);
			if (Collections.disjoint(assigned, context)) {
				removable.add(scope);
			}
		}
		tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Difference node) {
				if (readsVariableBoundOnlyOutside(node, getContextVariables(node))) scopedDifferences.add(node);
				super.meet(node);
			}
		});
		for (AbstractQueryModelNode scope : removable) {
			scope.setVariableScopeChange(false);
		}
		for (Difference difference : scopedDifferences) {
			Extension barrier = new Extension();
			difference.replaceWith(barrier);
			barrier.setArg(difference);
			barrier.setVariableScopeChange(true);
		}
	}

	/**
	 * Collects the variables assigned by BIND (or other extensions) and the MINUS nodes inside the given group, without
	 * looking into sub-selects.
	 */
	private static void collectAssignedVariablesAndDifferences(QueryModelNode group, Set<String> assigned, List<Difference> differences) {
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

			@Override
			public void meet(Difference node) {
				differences.add(node);
				super.meet(node);
			}
		});
	}

	/**
	 * Returns whether the right side of the given MINUS uses one of the given variables (the ones that may be bound
	 * around it) that its left side does not bind for sure. Only then the bindings from outside change what is
	 * subtracted: a variable that the left side always binds has to match on the right side anyway.
	 */
	private static boolean readsVariableBoundOnlyOutside(Difference difference, Set<String> context) {
		Set<String> variables = new HashSet<>(VarNameCollector.process(difference.getRightArg()));
		variables.retainAll(context);
		variables.removeAll(difference.getLeftArg().getAssuredBindingNames());
		return !variables.isEmpty();
	}

	/**
	 * Returns all variables that may already be bound when the given group is evaluated with the bindings of its
	 * surroundings: the variables of all join partners up to the enclosing (sub-)select. This is a superset, it does
	 * not depend on the join order chosen later.
	 */
	static Set<String> getContextVariables(QueryModelNode group) {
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
