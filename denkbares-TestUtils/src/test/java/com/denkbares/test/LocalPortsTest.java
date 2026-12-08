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

package com.denkbares.test;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 08.12.2026
 */
public class LocalPortsTest {

	private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

	@Test
	public void bindsAFreePort() throws IOException {
		try (ServerSocket socket = LocalPorts.bind("test server", () -> new ServerSocket(0, 1, LOOPBACK))) {
			assertTrue(socket.isBound());
		}
	}

	@Test
	public void triesAgainUntilThePortIsFree() throws Exception {
		ServerSocket taken = new ServerSocket(0, 1, LOOPBACK);
		Thread release = new Thread(() -> {
			try {
				Thread.sleep(300);
				taken.close();
			}
			catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});
		release.start();
		AtomicInteger attempts = new AtomicInteger();
		try (ServerSocket socket = LocalPorts.bind("test server", () -> {
			attempts.incrementAndGet();
			return new ServerSocket(taken.getLocalPort(), 1, LOOPBACK);
		})) {
			assertEquals(taken.getLocalPort(), socket.getLocalPort());
			assertEquals(2, attempts.get());
		}
		finally {
			release.join();
			taken.close();
		}
	}

	@Test
	public void failsWithTheStateOfThePortsIfThePortStaysTaken() throws IOException {
		try (ServerSocket taken = new ServerSocket(0, 1, LOOPBACK)) {
			BindException failure = assertThrows(BindException.class, () ->
					LocalPorts.bind("test server", 2, () -> new ServerSocket(taken.getLocalPort(), 1, LOOPBACK)));
			assertTrue(failure.getMessage(), failure.getMessage().contains("test server could not bind its port (attempt 2 of 2)"));
			assertTrue(failure.getMessage(), failure.getMessage().contains("bind to a free port now: loopback -> port "));
			assertTrue(failure.getCause() instanceof BindException);
		}
	}

	@Test
	public void recognizesAWrappedBindFailure() {
		AtomicInteger attempts = new AtomicInteger();
		assertThrows(BindException.class, () -> LocalPorts.bind("test server", 2, () -> {
			attempts.incrementAndGet();
			throw new IllegalStateException("start failed", new BindException("Address already in use"));
		}));
		assertEquals(2, attempts.get());
	}

	@Test
	public void throwsOtherFailuresAtOnce() {
		AtomicInteger attempts = new AtomicInteger();
		IOException failure = assertThrows(IOException.class, () -> LocalPorts.bind("test server", () -> {
			attempts.incrementAndGet();
			throw new IOException("no bind failure");
		}));
		assertEquals("no bind failure", failure.getMessage());
		assertEquals(1, attempts.get());
	}

	@Test
	public void readsTheSocketsOfProcNet() {
		LocalPorts.TcpSocket socket = LocalPorts.parse("   3: 0100007F:A4A1 0100007F:1F90 06 00000000:00000000 "
				+ "00:00000000 00000000  1000        0 316450 1 0000000000000000 100 0 0 10 0");
		assertEquals(new LocalPorts.TcpSocket(0xA4A1, "127.0.0.1:8080", "TIME_WAIT", "1000"), socket);

		LocalPorts.TcpSocket listening = LocalPorts.parse("   0: 00000000000000000000000001000000:1F90 "
				+ "00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 9 1 0 100 0 0 10 0");
		assertEquals(new LocalPorts.TcpSocket(8080, "0:0:0:0:0:0:0:0:0", "LISTEN", "0"), listening);

		assertNull(LocalPorts.parse("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"));
	}
}
