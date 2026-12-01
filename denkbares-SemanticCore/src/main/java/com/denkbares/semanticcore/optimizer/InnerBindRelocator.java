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
import java.util.List;
import java.util.Set;

import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.Projection;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.algebra.helpers.TupleExprs;
import org.eclipse.rdf4j.query.algebra.helpers.collectors.VarNameCollector;

/**
 * Moves a BIND that stands between the patterns of its group to the end of the group, if the patterns after it do not
 * use its variable.
 * <p>
 * RDF4J evaluates everything written before a BIND first, and only then the patterns after it, in any case. In
 * <pre>
 * { ?Substance a lns:Substance ; rdfs:label ?Label . BIND(CONCAT("[", ?Label, "]") AS ?Name)
 *   ?Process lns:ec ?EC . ?Substance lns:ec ?EC }
 * </pre>
 * it therefore starts with all substances, even if {@code ?Process} is already bound when the group is evaluated.
 * With the BIND at the end, the join optimizer is free to start with the pattern of the process (GraphDB places a
 * BIND directly behind the patterns binding its inputs as well). The BIND computes the same value at the end of the
 * group, so the results do not change.
 * <p>
 * The BIND stays where it is
 * <ul>
 * <li>if anything after it in the group uses its variable (pattern, later BIND, or a FILTER that is not at the end of
 * the group),</li>
 * <li>if one of its inputs is not bound for sure before it, but may be bound by a pattern after it,</li>
 * <li>if another part of the group contains a BIND or a sub-select, at any depth: RDF4J evaluates such parts first,
 * in the order of the query, and each with the bindings of the ones before it. A BIND in there may read a variable
 * bound by the patterns before this BIND (the overviews of KnowSEC do: {@code BIND(CONCAT(..., ?ProcessLabel) AS
 * ?Prozess)} in the groups after the processes), which would then be evaluated after it instead of before,</li>
 * <li>if it is the last element of its group already. It does not leave its group, so the group as a whole keeps its
 * place in the evaluation order.</li>
 * </ul>
 * BINDs whose inputs are not bound before them are the case of the {@link UnboundBindRelocator}, which runs first.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class InnerBindRelocator implements QueryOptimizer {

	@Override
	public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
		Set<String> givenBindings = bindings == null ? Collections.emptySet() : bindings.getBindingNames();
		List<Extension> extensions = new ArrayList<>();
		tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Extension node) {
				super.meet(node);
				extensions.add(node);
			}
		});
		for (Extension extension : extensions) {
			boolean relocated = false;
			for (ExtensionElem element : new ArrayList<>(extension.getElements())) {
				relocated |= relocate(extension, element, givenBindings);
			}
			if (relocated && extension.getElements().isEmpty()) {
				// without the node, the patterns before the BIND are no longer evaluated before all others. The nodes
				// that the UnboundBindRelocator has left empty stay: they keep the evaluation order of the query.
				extension.replaceWith(extension.getArg());
			}
		}
	}

	private static boolean relocate(Extension extension, ExtensionElem element, Set<String> givenBindings) {
		if (extension.isVariableScopeChange()) return false; // the root of its group
		String target = element.getName();
		Set<String> inputs = VarNameCollector.process(element.getExpr());
		if (!extension.getArg().getBindingNames().containsAll(inputs)) return false;
		if (UnboundBindRelocator.containsAggregateOrExists(element)) return false;
		Set<String> assuredInputs = extension.getArg().getAssuredBindingNames();

		// up to the root of the group, checking everything that will be evaluated before the BIND then
		TupleExpr group = extension;
		boolean joined = false;
		boolean usedByFilter = false;
		while (!TupleExprs.isVariableScopeChange(group)) {
			QueryModelNode parent = group.getParentNode();
			if (parent instanceof Join join) {
				if (usedByFilter) return false;
				TupleExpr sibling = (join.getLeftArg() == group) ? join.getRightArg() : join.getLeftArg();
				if (containsBindOrSubSelect(sibling)) return false;
				if (VarNameCollector.process(sibling).contains(target)) return false;
				Set<String> siblingBindings = sibling.getBindingNames();
				for (String input : inputs) {
					if (!assuredInputs.contains(input) && siblingBindings.contains(input)) return false;
				}
				joined = true;
			}
			else if (parent instanceof Extension other) {
				if (usedByFilter) return false;
				for (ExtensionElem otherElement : other.getElements()) {
					if (otherElement.getName().equals(target)) return false;
					if (VarNameCollector.process(otherElement.getExpr()).contains(target)) return false;
				}
			}
			else if (parent instanceof Filter filter) {
				// fine for the filters that end the group: the BIND is placed below them
				if (VarNameCollector.process(filter.getCondition()).contains(target)) usedByFilter = true;
			}
			else {
				break;
			}
			group = (TupleExpr) parent;
		}
		if (!joined) return false;
		if (UnboundBindRelocator.isBoundElsewhereInGroup(extension, element, group)) return false;
		if (givenBindings.contains(target) || ScopeChangeRemover.getContextVariables(group).contains(target)) return false;
		return UnboundBindRelocator.moveToEndOfGroup(extension, element, group);
	}

	private static boolean containsBindOrSubSelect(TupleExpr expr) {
		boolean[] found = { false };
		expr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Extension node) {
				found[0] = true;
			}

			@Override
			public void meet(Projection node) {
				found[0] = true;
			}
		});
		return found[0];
	}
}
