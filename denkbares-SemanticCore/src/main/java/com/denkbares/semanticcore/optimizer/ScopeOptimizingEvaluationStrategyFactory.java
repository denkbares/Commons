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
import java.util.List;
import java.util.function.Supplier;

import org.eclipse.rdf4j.collection.factory.api.CollectionFactory;
import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.algebra.Difference;
import org.eclipse.rdf4j.query.algebra.evaluation.EvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryEvaluationStep;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.federation.FederatedServiceResolver;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategyFactory;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.QueryEvaluationContext;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.QueryJoinOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.SameTermFilterOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.StandardQueryOptimizerPipeline;

/**
 * Evaluation strategy factory that uses the standard RDF4J optimizer pipeline, but runs the
 * {@link UnboundBindRelocator} and the {@link ScopeChangeRemover} first, both to evaluate more like GraphDB. For
 * the planning it moves BINDs out of the way of the join optimizer ({@link InnerBindRelocator}), gives the join
 * optimizer the {@link PathAwareEvaluationStatistics} and lets the {@link BoundJoinReplanner} plan again what the
 * join optimizer planned with too few bound variables. MINUS is evaluated with an index on the right solutions
 * ({@link IndexedMinusIteration}) instead of comparing every left solution with every right one. A
 * {@code FILTER (?x = <iri>)} inside (NOT) EXISTS sees the outer value of {@code ?x}
 * ({@link ExistsAwareSameTermFilterOptimizer}). Referenced by class
 * name from the sail config of the {@code *_OPTIMIZED} RDF4J repository configs, so it needs a public no-arg
 * constructor.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class ScopeOptimizingEvaluationStrategyFactory extends DefaultEvaluationStrategyFactory {

	private Supplier<CollectionFactory> collectionFactory = null;

	@Override
	public void setCollectionFactory(Supplier<CollectionFactory> collectionFactory) {
		super.setCollectionFactory(collectionFactory);
		this.collectionFactory = collectionFactory;
	}

	@Override
	public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
		IndexedMinusEvaluationStrategy strategy = new IndexedMinusEvaluationStrategy(tripleSource, dataset,
				getFederatedServiceResolver(), getQuerySolutionCacheThreshold(), statistics, isTrackResultSize());
		if (collectionFactory != null) strategy.setCollectionFactory(collectionFactory);
		List<QueryOptimizer> optimizers = new ArrayList<>();
		optimizers.add(new UnboundBindRelocator());
		optimizers.add(new InnerBindRelocator());
		optimizers.add(new ScopeChangeRemover());
		EvaluationStatistics pathAwareStatistics = new PathAwareEvaluationStatistics(statistics);
		for (QueryOptimizer optimizer : new StandardQueryOptimizerPipeline(strategy, tripleSource, pathAwareStatistics).getOptimizers()) {
			if (optimizer instanceof SameTermFilterOptimizer) {
				optimizers.add(new ExistsAwareSameTermFilterOptimizer());
				continue;
			}
			optimizers.add(optimizer);
			if (optimizer instanceof QueryJoinOptimizer) {
				optimizers.add(new BoundJoinReplanner(pathAwareStatistics, strategy.isTrackResultSize()));
			}
		}
		strategy.setOptimizerPipeline(() -> optimizers);
		return strategy;
	}

	/**
	 * Evaluates MINUS with an index on the right solutions instead of comparing every left solution with every right
	 * one, see {@link IndexedMinusIteration}.
	 */
	private static class IndexedMinusEvaluationStrategy extends DefaultEvaluationStrategy {

		IndexedMinusEvaluationStrategy(TripleSource tripleSource, Dataset dataset, FederatedServiceResolver serviceResolver,
				long querySolutionCacheThreshold, EvaluationStatistics statistics, boolean trackResultSize) {
			super(tripleSource, dataset, serviceResolver, querySolutionCacheThreshold, statistics, trackResultSize);
		}

		@Override
		protected QueryEvaluationStep prepare(Difference node, QueryEvaluationContext context) throws QueryEvaluationException {
			QueryEvaluationStep left = precompile(node.getLeftArg(), context);
			QueryEvaluationStep right = precompile(node.getRightArg(), context);
			return bindings -> new IndexedMinusIteration(left.evaluate(bindings), () -> right.evaluate(bindings));
		}
	}
}
