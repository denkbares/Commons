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
import org.eclipse.rdf4j.query.algebra.AbstractQueryModelNode;
import org.eclipse.rdf4j.query.algebra.AggregateOperator;
import org.eclipse.rdf4j.query.algebra.Exists;
import org.eclipse.rdf4j.query.algebra.Extension;
import org.eclipse.rdf4j.query.algebra.ExtensionElem;
import org.eclipse.rdf4j.query.algebra.Filter;
import org.eclipse.rdf4j.query.algebra.Join;
import org.eclipse.rdf4j.query.algebra.QueryModelNode;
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
 * patterns does not change. It is placed below the filters that end the group, so that they see its variable. BINDs
 * whose inputs are bound before them are not touched, neither are BINDs whose target is bound by anything else in the
 * group or around it (the relocated BIND would overwrite it).
 * <p>
 * Not covered: a BIND whose inputs are bound only outside of its UNION branch (GraphDB binds it) or by a following
 * OPTIONAL, and a FILTER written before the BIND that uses its variable.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class UnboundBindRelocator implements QueryOptimizer {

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
			for (ExtensionElem element : new ArrayList<>(extension.getElements())) {
				relocate(extension, element, givenBindings);
			}
		}
	}

	private static void relocate(Extension extension, ExtensionElem element, Set<String> givenBindings) {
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
		String target = element.getName();
		if (isBoundElsewhereInGroup(extension, element, group)) return;
		if (givenBindings.contains(target) || ScopeChangeRemover.getContextVariables(group).contains(target)) return;
		moveToEndOfGroup(extension, element, group);
	}

	/**
	 * Moves the given element from its extension into a new extension at the end of the group with the given root:
	 * below the filters that end the group, so that they see the target. Returns false if that is where it is already.
	 */
	static boolean moveToEndOfGroup(Extension extension, ExtensionElem element, TupleExpr group) {
		TupleExpr position = group;
		while (position instanceof Filter filter) {
			position = filter.getArg();
		}
		if (position == extension) return false;

		List<ExtensionElem> remaining = new ArrayList<>(extension.getElements());
		remaining.remove(element);
		extension.setElements(remaining);
		Extension relocated = new Extension();
		position.replaceWith(relocated);
		relocated.setArg(position);
		relocated.addElement(element);
		// if it wraps the root of the group, it is the root now and carries the scope of the group
		if (position instanceof AbstractQueryModelNode root && root.isVariableScopeChange()) {
			root.setVariableScopeChange(false);
			relocated.setVariableScopeChange(true);
		}
		return true;
	}

	static boolean containsAggregateOrExists(ExtensionElem element) {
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
	 * Returns whether the target of the given element is bound in the group by anything else than the element itself:
	 * by the patterns before it, by another BIND or by any pattern joined on the way up to the root of the group
	 * (triple patterns, paths, VALUES, sub-selects, unions...).
	 */
	static boolean isBoundElsewhereInGroup(Extension extension, ExtensionElem element, TupleExpr group) {
		String target = element.getName();
		if (extension.getArg().getBindingNames().contains(target)) return true;
		QueryModelNode child = null;
		QueryModelNode node = extension;
		while (true) {
			if (node instanceof Extension other) {
				for (ExtensionElem otherElement : other.getElements()) {
					if (otherElement != element && otherElement.getName().equals(target)) return true;
				}
			}
			else if (node instanceof Join join) {
				TupleExpr sibling = (join.getLeftArg() == child) ? join.getRightArg() : join.getLeftArg();
				if (sibling.getBindingNames().contains(target)) return true;
			}
			if (node == group) return false;
			child = node;
			node = node.getParentNode();
		}
	}
}
