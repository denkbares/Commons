/*
 * Copyright (C) 2019 denkbares GmbH, Germany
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

package com.denkbares.semanticcore;

import java.util.concurrent.atomic.AtomicLong;

import javax.xml.datatype.XMLGregorianCalendar;

import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Triple;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.sail.memory.model.MemBNode;
import org.eclipse.rdf4j.sail.memory.model.MemIRI;
import org.eclipse.rdf4j.sail.memory.model.MemLiteral;
import org.eclipse.rdf4j.sail.memory.model.MemTriple;
import org.eclipse.rdf4j.sail.memory.model.MemValueFactory;

/**
 * This is based on {@link MemValueFactory} and reuses/shares created values. It has a slight concurrency optimization
 * by using atomic long instead of synchronizing to create new b-nodes.
 * <p>
 * The factory may be used by many threads at the same time (e.g. as the one value factory of all ontologies of a wiki,
 * compiled in parallel), so it creates new values atomically: the {@link MemValueFactory} shares each value by an
 * <tt>WeakObjectRegistry</tt>, and the values of one factory are equal to each other only if they are the same instance
 * (see {@link MemIRI#equals(Object)}). In RDF4J 4.3, two threads creating the same new value at the same time may both
 * miss it in the registry, and both add their own instance, as the registry checks for an existing value only with that
 * instance-based equality. The two instances are then not equal, e.g. a set holding the first one does not contain the
 * value created from the same IRI string later. Values that already exist are still looked up without any locking.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 13.09.16
 */
public class OptimizedMemValueFactory extends MemValueFactory {

	private static final int CREATION_LOCK_COUNT = 64;

	private final AtomicLong bNodeNumber = new AtomicLong(1L);

	/**
	 * Locks for creating new values, chosen by the hash code of the value, so values that are equal by RDF semantics get
	 * the same lock. They are only taken if the value does not exist yet, and nothing else is locked while holding one.
	 */
	private final Object[] creationLocks = new Object[CREATION_LOCK_COUNT];
	/**
	 * Lock for values the registry of {@link MemValueFactory} creates without a lookup we could do first. Creating a
	 * triple creates its subject, predicate and object while holding it, so it is always taken before a creation lock.
	 */
	private final Object compositeLock = new Object();

	public OptimizedMemValueFactory() {
		for (int i = 0; i < CREATION_LOCK_COUNT; i++) {
			creationLocks[i] = new Object();
		}
	}

	private Object creationLock(Object value) {
		return creationLocks[Math.floorMod(value.hashCode(), CREATION_LOCK_COUNT)];
	}

	@Override
	public BNode createBNode() {
		return super.createBNode("n" + this.bNodeNumber.getAndIncrement());
	}

	public long getBNodeNumber() {
		return this.bNodeNumber.get();
	}

	public void setBNodeNumber(long number) {
		this.bNodeNumber.set(number);
	}

	@Override
	public MemIRI getOrCreateMemURI(IRI uri) {
		MemIRI existing = getMemURI(uri);
		if (existing != null) return existing;
		synchronized (creationLock(uri)) {
			return super.getOrCreateMemURI(uri);
		}
	}

	@Override
	public MemBNode getOrCreateMemBNode(BNode bnode) {
		MemBNode existing = getMemBNode(bnode);
		if (existing != null) return existing;
		synchronized (creationLock(bnode)) {
			return super.getOrCreateMemBNode(bnode);
		}
	}

	@Override
	public MemLiteral getOrCreateMemLiteral(Literal literal) {
		MemLiteral existing = getMemLiteral(literal);
		if (existing != null) return existing;
		synchronized (creationLock(literal)) {
			return super.getOrCreateMemLiteral(literal);
		}
	}

	@Override
	public MemTriple getOrCreateMemTriple(Triple triple) {
		synchronized (compositeLock) {
			return super.getOrCreateMemTriple(triple);
		}
	}

	@Override
	public IRI createIRI(String namespace, String localName) {
		// the implementation of the super class adds to the registry directly, not via getOrCreateMemURI
		return getOrCreateMemURI(SimpleValueFactory.getInstance().createIRI(namespace, localName));
	}

	@Override
	public Literal createLiteral(boolean value) {
		synchronized (compositeLock) {
			return super.createLiteral(value);
		}
	}

	@Override
	public Literal createLiteral(XMLGregorianCalendar calendar) {
		synchronized (compositeLock) {
			return super.createLiteral(calendar);
		}
	}
}
