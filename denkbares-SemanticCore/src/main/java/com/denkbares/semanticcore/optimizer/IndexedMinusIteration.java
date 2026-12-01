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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.common.iteration.FilterIteration;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.QueryResults;

/**
 * MINUS with the same result as RDF4J's SPARQLMinusIteration, but without comparing every left solution with every
 * right solution. The right solutions are indexed by the value of a variable that is bound in all of them; a left
 * solution that binds this variable is only compared with the right solutions of the same value, the others cannot be
 * compatible with it. A left solution binding none of these variables is compared with all right solutions, as before.
 * <p>
 * RDF4J 4.3 compares each left solution with all right solutions, so a MINUS over thousands of solutions on both sides
 * takes seconds, where GraphDB needs milliseconds (e.g. the check of the languages of the labels in CBX wikis).
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class IndexedMinusIteration extends FilterIteration<BindingSet, QueryEvaluationException> {

	private final Supplier<CloseableIteration<BindingSet, QueryEvaluationException>> rightSupplier;
	private CloseableIteration<BindingSet, QueryEvaluationException> right;
	private List<BindingSet> excluded;
	/** variables bound in every right solution, with the right solutions by their value, built on first use */
	private Map<String, Map<Value, List<BindingSet>>> index;

	public IndexedMinusIteration(CloseableIteration<BindingSet, QueryEvaluationException> left,
			Supplier<CloseableIteration<BindingSet, QueryEvaluationException>> rightSupplier) {
		super(left);
		this.rightSupplier = rightSupplier;
	}

	@Override
	protected boolean accept(BindingSet bindings) throws QueryEvaluationException {
		if (excluded == null) initialize();
		for (Map.Entry<String, Map<Value, List<BindingSet>>> entry : index.entrySet()) {
			Value value = bindings.getValue(entry.getKey());
			if (value == null) continue;
			Map<Value, List<BindingSet>> byValue = entry.getValue();
			if (byValue == null) {
				byValue = new HashMap<>();
				for (BindingSet candidate : excluded) {
					byValue.computeIfAbsent(candidate.getValue(entry.getKey()), k -> new ArrayList<>(1)).add(candidate);
				}
				entry.setValue(byValue);
			}
			for (BindingSet candidate : byValue.getOrDefault(value, List.of())) {
				if (excludes(candidate, bindings)) return false;
			}
			return true;
		}
		for (BindingSet candidate : excluded) {
			if (excludes(candidate, bindings)) return false;
		}
		return true;
	}

	private void initialize() {
		right = rightSupplier.get();
		List<BindingSet> solutions = new ArrayList<>();
		try {
			while (right.hasNext()) solutions.add(right.next());
		}
		finally {
			right.close();
		}
		excluded = solutions;
		index = new LinkedHashMap<>();
		if (solutions.isEmpty()) return;
		for (String name : solutions.get(0).getBindingNames()) {
			boolean everywhere = true;
			for (BindingSet solution : solutions) {
				if (solution.getValue(name) == null) {
					everywhere = false;
					break;
				}
			}
			if (everywhere) index.put(name, null);
		}
	}

	/** exactly the test of SPARQLMinusIteration.accept */
	private static boolean excludes(BindingSet excludedSet, BindingSet bindings) {
		Set<String> names = bindings.getBindingNames();
		boolean shared = false;
		for (String name : excludedSet.getBindingNames()) {
			if (names.contains(name)) {
				shared = true;
				break;
			}
		}
		return shared && QueryResults.bindingSetsCompatible(excludedSet, bindings);
	}

	@Override
	protected void handleClose() throws QueryEvaluationException {
		try {
			super.handleClose();
		}
		finally {
			if (right != null) right.close();
		}
	}
}
