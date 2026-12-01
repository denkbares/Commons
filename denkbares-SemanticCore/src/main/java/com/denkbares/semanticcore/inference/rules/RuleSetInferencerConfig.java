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

package com.denkbares.semanticcore.inference.rules;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.util.Models;
import org.eclipse.rdf4j.sail.config.AbstractDelegatingSailImplConfig;
import org.eclipse.rdf4j.sail.config.SailConfigException;
import org.eclipse.rdf4j.sail.config.SailImplConfig;

/**
 * Configuration of the {@link RuleSetInferencer}: the class path resource of its rule set.
 *
 * @author Albrecht Striffler (denkbares GmbH) + Claude
 * @created 01.12.2026
 */
public class RuleSetInferencerConfig extends AbstractDelegatingSailImplConfig {

	public static final IRI RULE_SET = SimpleValueFactory.getInstance()
			.createIRI("http://www.denkbares.com/semanticcore/config#ruleSet");

	private String ruleSet;

	public RuleSetInferencerConfig() {
		super(RuleSetInferencerFactory.SAIL_TYPE);
	}

	public RuleSetInferencerConfig(String ruleSet, SailImplConfig delegate) {
		super(RuleSetInferencerFactory.SAIL_TYPE, delegate);
		this.ruleSet = ruleSet;
	}

	public String getRuleSet() {
		return ruleSet;
	}

	@Override
	public void validate() throws SailConfigException {
		super.validate();
		if (ruleSet == null) throw new SailConfigException("no rule set given");
	}

	@Override
	public Resource export(Model model) {
		Resource node = super.export(model);
		if (ruleSet != null) model.add(node, RULE_SET, SimpleValueFactory.getInstance().createLiteral(ruleSet));
		return node;
	}

	@Override
	public void parse(Model model, Resource node) throws SailConfigException {
		super.parse(model, node);
		Models.objectLiteral(model.getStatements(node, RULE_SET, null)).ifPresent(literal -> ruleSet = literal.stringValue());
	}
}
