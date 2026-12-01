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

/**
 * RDF4J memory store with RDFS reasoning, extended with inverseOf and possibly more.
 * Same as {@link RdfsPlusConfig}, but named after RDF4J instead of its former name Sesame.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 01.12.2026
 */
public class RdfsPlusRdf4jConfig extends RdfsPlusConfig {

	@Override
	public String getName() {
		return "RDFS_PLUS_RDF4J";
	}
}
