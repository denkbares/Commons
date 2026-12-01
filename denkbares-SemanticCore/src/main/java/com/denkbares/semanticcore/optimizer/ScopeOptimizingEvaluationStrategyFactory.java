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

import org.eclipse.rdf4j.query.Dataset;
import org.eclipse.rdf4j.query.algebra.evaluation.EvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.QueryOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategyFactory;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.QueryJoinOptimizer;
import org.eclipse.rdf4j.query.algebra.evaluation.optimizer.StandardQueryOptimizerPipeline;

/**
 * Evaluation strategy factory that uses the standard RDF4J optimizer pipeline, but runs the
 * {@link UnboundBindRelocator} and the {@link ScopeChangeRemover} first, both to evaluate more like GraphDB. For
 * the planning it moves BINDs out of the way of the join optimizer ({@link InnerBindRelocator}), gives the join
 * optimizer the {@link PathAwareEvaluationStatistics} and lets the {@link BoundJoinReplanner} plan again what the
 * join optimizer planned with too few bound variables. Referenced by class name from the sail config of the
 * {@code *_OPTIMIZED} RDF4J repository configs, so it needs a public no-arg constructor.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class ScopeOptimizingEvaluationStrategyFactory extends DefaultEvaluationStrategyFactory {

	@Override
	public EvaluationStrategy createEvaluationStrategy(Dataset dataset, TripleSource tripleSource, EvaluationStatistics statistics) {
		EvaluationStrategy strategy = super.createEvaluationStrategy(dataset, tripleSource, statistics);
		List<QueryOptimizer> optimizers = new ArrayList<>();
		optimizers.add(new UnboundBindRelocator());
		optimizers.add(new InnerBindRelocator());
		optimizers.add(new ScopeChangeRemover());
		EvaluationStatistics pathAwareStatistics = new PathAwareEvaluationStatistics(statistics);
		for (QueryOptimizer optimizer : new StandardQueryOptimizerPipeline(strategy, tripleSource, pathAwareStatistics).getOptimizers()) {
			optimizers.add(optimizer);
			if (optimizer instanceof QueryJoinOptimizer) {
				optimizers.add(new BoundJoinReplanner(pathAwareStatistics, strategy.isTrackResultSize()));
			}
		}
		strategy.setOptimizerPipeline(() -> optimizers);
		return strategy;
	}
}
