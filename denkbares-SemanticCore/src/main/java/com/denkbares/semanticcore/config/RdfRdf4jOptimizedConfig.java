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

package com.denkbares.semanticcore.config;

import java.util.Map;

import org.eclipse.rdf4j.repository.config.RepositoryConfigException;
import org.eclipse.rdf4j.repository.sail.config.SailRepositoryConfig;
import org.eclipse.rdf4j.sail.memory.config.MemoryStoreConfig;

import com.denkbares.semanticcore.optimizer.ScopeOptimizingEvaluationStrategyFactory;

/**
 * Like {@link RdfRdf4jConfig} (RDF4J memory store, no reasoning), but evaluating the queries with the
 * {@link ScopeOptimizingEvaluationStrategyFactory}, to run queries written against GraphDB without rewriting them:
 * <ul>
 * <li>{@link com.denkbares.semanticcore.optimizer.ScopeChangeRemover}: groups (e.g. UNION branches with a BIND) get
 * the outer bindings passed in, instead of being evaluated on the whole store,</li>
 * <li>{@link com.denkbares.semanticcore.optimizer.UnboundBindRelocator}: a BIND written before the patterns binding
 * its inputs is evaluated after them,</li>
 * <li>{@link com.denkbares.semanticcore.optimizer.PathAwareEvaluationStatistics}: paths like {@code p+} are planned
 * by the size of their predicate.</li>
 * </ul>
 * What still differs from GraphDB is listed in the documentation of these classes.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class RdfRdf4jOptimizedConfig implements RepositoryConfig {

	@Override
	public org.eclipse.rdf4j.repository.config.RepositoryConfig createRepositoryConfig(String repositoryId, String repositoryLabel, Map<String, String> overrides) throws RepositoryConfigException {
		MemoryStoreConfig memoryStoreConfig = new MemoryStoreConfig();
		memoryStoreConfig.setEvaluationStrategyFactoryClassName(ScopeOptimizingEvaluationStrategyFactory.class.getName());
		return new org.eclipse.rdf4j.repository.config.RepositoryConfig(repositoryId, new SailRepositoryConfig(memoryStoreConfig));
	}

	@Override
	public String getName() {
		return "RDF_RDF4J_OPTIMIZED";
	}
}
