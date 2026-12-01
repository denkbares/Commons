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

import com.denkbares.semanticcore.inference.rules.RuleSetInferencerConfig;
import com.denkbares.semanticcore.optimizer.ScopeOptimizingEvaluationStrategyFactory;

/**
 * RDF4J memory store with OWL-Horst (optimized) with property chains, the same rules as GraphDB OWL_HORST_OPTIMIZED_WITH_PROPERTY_CHAINS reasoning, materialized by the
 * {@link com.denkbares.semanticcore.inference.rules.RuleSetInferencer}, and the query optimizers of the
 * {@code *_RDF4J_OPTIMIZED} configs. Meant as a replacement of the GraphDB config without GraphDB.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class OwlHorstRdf4jOptimizedPropertyChainsConfig implements RepositoryConfig {

	public static final String RULE_SET = "/com/denkbares/semanticcore/inference/rules/owl-horst-optimized-with-property-chains.pie";

	@Override
	public org.eclipse.rdf4j.repository.config.RepositoryConfig createRepositoryConfig(String repositoryId, String repositoryLabel, Map<String, String> overrides) throws RepositoryConfigException {
		MemoryStoreConfig memoryStoreConfig = new MemoryStoreConfig();
		memoryStoreConfig.setEvaluationStrategyFactoryClassName(ScopeOptimizingEvaluationStrategyFactory.class.getName());
		SailRepositoryConfig repositoryTypeSpec = new SailRepositoryConfig(new RuleSetInferencerConfig(RULE_SET, memoryStoreConfig));
		return new org.eclipse.rdf4j.repository.config.RepositoryConfig(repositoryId, repositoryTypeSpec);
	}

	@Override
	public String getName() {
		return "OWL_HORST_RDF4J_OPTIMIZED_WITH_PROPERTY_CHAINS";
	}
}
