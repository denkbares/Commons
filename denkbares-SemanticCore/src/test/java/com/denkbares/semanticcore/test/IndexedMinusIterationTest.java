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
import java.util.Random;

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.common.iteration.CloseableIteratorIteration;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryBindingSet;
import org.eclipse.rdf4j.query.algebra.evaluation.iterator.SPARQLMinusIteration;
import org.junit.Test;

import com.denkbares.semanticcore.optimizer.IndexedMinusIteration;

import static org.junit.Assert.assertEquals;

/**
 * The indexed MINUS has to give exactly the result of RDF4J's MINUS: random solutions with bound and unbound
 * variables and few values, so that compatible and incompatible pairs and shared and disjoint domains all occur, and
 * the right solutions often all bind one variable, so that the index is used.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class IndexedMinusIterationTest {

	private static final String[] VARIABLES = { "a", "b", "c", "d" };

	@Test
	public void sameResultAsRdf4jMinus() {
		Random random = new Random(4711);
		ValueFactory factory = SimpleValueFactory.getInstance();
		Value[] values = { factory.createIRI("urn:x"), factory.createIRI("urn:y"), factory.createLiteral("x"),
				factory.createLiteral("x", "de"), factory.createLiteral(1) };
		for (int round = 0; round < 20000; round++) {
			String always = round % 3 == 0 ? null : VARIABLES[random.nextInt(VARIABLES.length)];
			List<BindingSet> left = solutions(random, values, 1 + random.nextInt(12), null);
			List<BindingSet> right = solutions(random, values, random.nextInt(12), always);
			List<BindingSet> expected = collect(new SPARQLMinusIteration<>(iteration(left), iteration(right)));
			List<BindingSet> actual = collect(new IndexedMinusIteration(iteration(left), () -> iteration(right)));
			assertEquals("left " + left + ", right " + right, expected, actual);
		}
	}

	private static List<BindingSet> solutions(Random random, Value[] values, int count, String always) {
		List<BindingSet> solutions = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			QueryBindingSet solution = new QueryBindingSet();
			for (String variable : VARIABLES) {
				if (variable.equals(always) || random.nextInt(3) > 0) {
					solution.setBinding(variable, values[random.nextInt(values.length)]);
				}
			}
			solutions.add(solution);
		}
		return solutions;
	}

	private static CloseableIteration<BindingSet, QueryEvaluationException> iteration(List<BindingSet> solutions) {
		return new CloseableIteratorIteration<>(solutions.iterator());
	}

	private static List<BindingSet> collect(CloseableIteration<BindingSet, QueryEvaluationException> iteration) {
		List<BindingSet> result = new ArrayList<>();
		while (iteration.hasNext()) result.add(iteration.next());
		iteration.close();
		return result;
	}
}
