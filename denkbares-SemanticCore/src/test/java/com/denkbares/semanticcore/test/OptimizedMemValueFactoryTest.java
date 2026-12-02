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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import org.eclipse.rdf4j.model.Value;
import org.junit.Test;

import com.denkbares.semanticcore.OptimizedMemValueFactory;

import static org.junit.Assert.assertEquals;

/**
 * The shared value factory is used by the compile threads of several ontologies at the same time. Values created from
 * the same string at the same time have to be equal: before the fix, two threads could both create a new value, and
 * the two instances were not equal (a set of IRIs did not contain the IRI created from the same string later).
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 02.12.2026
 */
public class OptimizedMemValueFactoryTest {

	private static final int THREADS = 16;
	private static final int ROUNDS = 50;
	private static final int VALUES = 200;

	@Test
	public void concurrentlyCreatedIRIsAreEqual() throws Exception {
		OptimizedMemValueFactory factory = new OptimizedMemValueFactory();
		assertNoUnequalValues(factory, (round) -> (i) -> factory.createIRI("http://example.org/round" + round + "#value" + i));
	}

	@Test
	public void concurrentlyCreatedIRIsFromNamespaceAndLocalNameAreEqual() throws Exception {
		OptimizedMemValueFactory factory = new OptimizedMemValueFactory();
		assertNoUnequalValues(factory, (round) -> (i) -> factory.createIRI("http://example.org/round" + round + "#", "value" + i));
	}

	@Test
	public void concurrentlyCreatedLiteralsAreEqual() throws Exception {
		OptimizedMemValueFactory factory = new OptimizedMemValueFactory();
		assertNoUnequalValues(factory, (round) -> (i) -> factory.createLiteral("round " + round + " value " + i, "de"));
	}

	@Test
	public void concurrentlyCreatedBNodesAreEqual() throws Exception {
		OptimizedMemValueFactory factory = new OptimizedMemValueFactory();
		assertNoUnequalValues(factory, (round) -> (i) -> factory.createBNode("r" + round + "b" + i));
	}

	/**
	 * All threads start together and create the same new values of a round, the values are kept, like caches of the
	 * compilation keep them. Every value has to be equal to the ones of the other threads, and to the value created
	 * afterwards.
	 */
	private static void assertNoUnequalValues(OptimizedMemValueFactory factory, IntFunction<IntFunction<Value>> creator) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(THREADS);
		List<Value> keep = new ArrayList<>();
		int unequal = 0;
		String example = null;
		try {
			for (int round = 0; round < ROUNDS; round++) {
				IntFunction<Value> create = creator.apply(round);
				CyclicBarrier barrier = new CyclicBarrier(THREADS);
				List<Future<Value[]>> futures = new ArrayList<>();
				for (int t = 0; t < THREADS; t++) {
					futures.add(pool.submit(() -> {
						barrier.await();
						Value[] values = new Value[VALUES];
						for (int i = 0; i < VALUES; i++) {
							values[i] = create.apply(i);
						}
						return values;
					}));
				}
				List<Value[]> results = new ArrayList<>();
				for (Future<Value[]> future : futures) {
					results.add(future.get());
				}
				for (int i = 0; i < VALUES; i++) {
					Set<Value> set = new HashSet<>();
					for (Value[] values : results) {
						set.add(values[i]);
					}
					Value later = create.apply(i);
					if (set.size() != 1 || !set.contains(later)) {
						unequal++;
						if (example == null) example = later.stringValue();
					}
				}
				results.forEach(values -> keep.addAll(List.of(values)));
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertEquals("values created at the same time are not equal, e.g. " + example, 0, unequal);
	}
}
