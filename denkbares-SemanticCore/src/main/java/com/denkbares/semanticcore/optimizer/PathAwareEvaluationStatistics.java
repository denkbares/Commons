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

import org.eclipse.rdf4j.query.algebra.ArbitraryLengthPath;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;

/**
 * Statistics for the join optimizer that estimate an arbitrary length path ({@code ?a lns:p+ ?b},
 * {@code ?a lns:p* ?b}) by its actual path expression. RDF4J 4.3 estimates such a path like a pattern with any
 * predicate, i.e. like the whole store, so the join optimizer postpones it to the very end, often after cross products
 * of unrelated patterns. GraphDB instead starts the path at its bound end. All other estimates come from the store's
 * own statistics.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class PathAwareEvaluationStatistics extends EvaluationStatistics {

	private final EvaluationStatistics delegate;

	public PathAwareEvaluationStatistics(EvaluationStatistics delegate) {
		this.delegate = delegate;
	}

	@Override
	public double getCardinality(TupleExpr expr) {
		if (expr instanceof ArbitraryLengthPath path) {
			// like RDF4J, assume paths of about two steps, but over the path's own predicate
			return 2 * delegate.getCardinality(path.getPathExpression());
		}
		return delegate.getCardinality(expr);
	}
}
