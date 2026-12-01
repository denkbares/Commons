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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.AbstractQueryModelNode;
import org.eclipse.rdf4j.query.algebra.AggregateOperator;
import org.eclipse.rdf4j.query.algebra.Exists;
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.Projection;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
import org.eclipse.rdf4j.query.algebra.StatementPattern;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor;
import org.eclipse.rdf4j.query.algebra.helpers.collectors.VarNameCollector;

/**
 * Moves a BIND whose input variables are not bound by the patterns before it, but further down in the same group, to
 * the end of that group. With strict SPARQL semantics such a BIND sees its inputs unbound (e.g.
 * {@code BIND(?EC_tmp AS ?EC)} before the pattern binding {@code ?EC_tmp} leaves {@code ?EC} empty). GraphDB places
 * every BIND after its inputs, and the KnowWE queries are written against GraphDB.
 * <p>
 * Only the binding is moved, the original BIND node stays in place (without elements), so the evaluation order of the
 * patterns does not change. BINDs whose inputs are bound before them are not touched.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class UnboundBindRelocator implements QueryOptimizer {

	@Override
	public void optimize(TupleExpr tupleExpr, Dataset dataset, BindingSet bindings) {
		List<Extension> extensions = new ArrayList<>();
		tupleExpr.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(Extension node) {
				super.meet(node);
				extensions.add(node);
			}
		});
		for (Extension extension : extensions) {
			for (ExtensionElem element : new ArrayList<>(extension.getElements())) {
				relocate(extension, element);
			}
		}
	}

	private static void relocate(Extension extension, ExtensionElem element) {
		Set<String> inputs = VarNameCollector.process(element.getExpr());
		if (inputs.isEmpty() || extension.getArg().getBindingNames().containsAll(inputs)) return;
		if (containsAggregateOrExists(element)) return;

		// the group: the chain of joins, binds and filters above the extension, up to a scope boundary
		TupleExpr group = extension;
		while (group.getParentNode() instanceof Join
				|| group.getParentNode() instanceof Extension
				|| group.getParentNode() instanceof Filter) {
			if (group != extension && group instanceof AbstractQueryModelNode node && node.isVariableScopeChange()) break;
			group = (TupleExpr) group.getParentNode();
		}
		if (group == extension || !group.getBindingNames().containsAll(inputs)) return;
		if (getOtherAssignedVariables(group, element).contains(element.getName())) return;

		List<ExtensionElem> remaining = new ArrayList<>(extension.getElements());
		remaining.remove(element);
		extension.setElements(remaining);
		Extension relocated = new Extension();
		group.replaceWith(relocated);
		relocated.setArg(group);
		relocated.addElement(element);
	}

	private static boolean containsAggregateOrExists(ExtensionElem element) {
		boolean[] found = { false };
		element.getExpr().visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			protected void meetNode(QueryModelNode node) {
				if (node instanceof AggregateOperator || node instanceof Exists) found[0] = true;
				super.meetNode(node);
			}
		});
		return found[0];
	}

	/**
	 * All variables bound in the group by anything else than the given element.
	 */
	private static Set<String> getOtherAssignedVariables(TupleExpr group, ExtensionElem element) {
		Set<String> names = new HashSet<>();
		group.visit(new AbstractQueryModelVisitor<RuntimeException>() {
			@Override
			public void meet(ExtensionElem node) {
				if (node != element) names.add(node.getName());
			}

			@Override
			public void meet(StatementPattern node) {
				names.addAll(node.getBindingNames());
			}

			@Override
			public void meet(Projection node) {
				names.addAll(node.getBindingNames());
			}
		});
		return names;
	}
}
