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
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * For tests that start a server: binds the server port with retries, and tells how the local ports are used when the
 * bind fails.
 * <p>
 * Tests should let the system choose a free port (port 0). On build nodes even that fails now and then with "Address
 * already in use", which for port 0 means that the system found no free ephemeral port at that moment. {@link #bind}
 * tries such a bind again after a pause, and writes the state of the local ports ({@link #describe()}) to stderr for
 * each failed attempt, so the build log shows what has used up the ports. Typical use:
 * <pre>
 * ServerSocket socket = LocalPorts.bind("device mock", () -> new ServerSocket(0));
 * </pre>
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 08.12.2026
 */
public final class LocalPorts {

	public static final int DEFAULT_ATTEMPTS = 5;
	private static final long RETRY_PAUSE_MILLIS = 1000;
	private static final int TOP = 5;

	// include/net/tcp_states.h
	private static final List<String> STATES = List.of("?", "ESTABLISHED", "SYN_SENT", "SYN_RECV", "FIN_WAIT1",
			"FIN_WAIT2", "TIME_WAIT", "CLOSE", "CLOSE_WAIT", "LAST_ACK", "LISTEN", "CLOSING");

	private LocalPorts() {
	}

	/**
	 * Starts something that binds a local port, and returns what it has started.
	 */
	@FunctionalInterface
	public interface Binder<T> {
		/**
		 * Has to release everything it has opened if it fails, as it is called again then.
		 */
		T bind() throws IOException;
	}

	/**
	 * Runs the binder, up to {@link #DEFAULT_ATTEMPTS} times if it fails with a {@link BindException} (also as the
	 * cause of the failure). Any other failure is thrown at once.
	 *
	 * @param what   names the server in the messages
	 * @param binder starts the server
	 * @return the result of the binder
	 * @throws BindException if the last attempt failed to bind, too; the message has the state of the local ports
	 */
	public static <T> T bind(String what, Binder<T> binder) throws IOException {
		return bind(what, DEFAULT_ATTEMPTS, binder);
	}

	/**
	 * Like {@link #bind(String, Binder)}, with the given number of attempts.
	 */
	public static <T> T bind(String what, int attempts, Binder<T> binder) throws IOException {
		for (int attempt = 1; ; attempt++) {
			try {
				return binder.bind();
			}
			catch (IOException | RuntimeException e) {
				if (!isBindFailure(e)) throw e;
				String message = what + " could not bind its port (attempt " + attempt + " of " + attempts + "): "
						+ e.getMessage() + "\n" + describe();
				// not logged: the log configuration of the test must not hide it
				System.err.println(message);
				BindException failure = new BindException(message);
				failure.initCause(e);
				if (attempt >= attempts) throw failure;
				try {
					Thread.sleep(RETRY_PAUSE_MILLIS);
				}
				catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw failure;
				}
			}
		}
	}

	private static boolean isBindFailure(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof BindException) return true;
		}
		return false;
	}

	/**
	 * Describes how the local TCP ports are used right now: whether a free port can be bound at this moment, the
	 * ephemeral port range, the sockets by state, and who holds them. All but the first comes from /proc/net, so it is
	 * available on Linux only.
	 */
	public static String describe() {
		List<String> lines = new ArrayList<>();
		lines.add("bind to a free port now: loopback -> " + probe(InetAddress.getLoopbackAddress())
				+ ", any address -> " + probe(null));

		int[] range = ephemeralRange();
		int rangeSize = range == null ? 0 : range[1] - range[0] + 1;
		if (range != null) {
			List<String> reserved = read("/proc/sys/net/ipv4/ip_local_reserved_ports");
			lines.add("ephemeral ports: " + range[0] + "-" + range[1] + " (" + rangeSize + "), reserved: "
					+ (reserved.isEmpty() || reserved.get(0).isBlank() ? "none" : reserved.get(0).trim()));
		}
		for (String line : read("/proc/net/sockstat")) {
			if (line.startsWith("TCP")) lines.add("sockstat " + line);
		}

		List<TcpSocket> sockets = new ArrayList<>();
		for (String file : List.of("/proc/net/tcp", "/proc/net/tcp6")) {
			// the first line is the header
			read(file).stream().skip(1).map(LocalPorts::parse).filter(s -> s != null).forEach(sockets::add);
		}
		if (sockets.isEmpty()) {
			lines.add("no TCP sockets listed in /proc/net (not Linux?)");
		}
		else {
			lines.add("TCP sockets: " + sockets.size() + " (" + top(sockets, sockets.size(), TcpSocket::state) + ")");
			if (range != null) {
				long used = sockets.stream().map(TcpSocket::localPort)
						.filter(port -> port >= range[0] && port <= range[1]).distinct().count();
				lines.add("ephemeral ports in use: " + used + " of " + rangeSize);
			}
			lines.add("most connections to: " + top(sockets.stream()
					.filter(socket -> !"LISTEN".equals(socket.state())).toList(), TOP, TcpSocket::remote));
			lines.add("sockets by user id: " + top(sockets, TOP, TcpSocket::uid));
		}
		return lines.stream().map(line -> "  " + line).collect(Collectors.joining("\n"));
	}

	record TcpSocket(int localPort, String remote, String state, String uid) {
	}

	/**
	 * Reads one line of /proc/net/tcp or tcp6, e.g. <tt>0: 0100007F:0277 00000000:0000 0A ...</tt> (number, local
	 * address, remote address, state, 3 more fields, user id). Returns null if it is no such line.
	 */
	static TcpSocket parse(String line) {
		String[] fields = line.trim().split("\\s+");
		if (fields.length < 8) return null;
		try {
			int localPort = Integer.parseInt(fields[1].substring(fields[1].lastIndexOf(':') + 1), 16);
			int state = Integer.parseInt(fields[3], 16);
			return new TcpSocket(localPort, endpoint(fields[2]), state < STATES.size() ? STATES.get(state) : fields[3], fields[7]);
		}
		catch (NumberFormatException e) {
			return null;
		}
	}

	private static String endpoint(String field) {
		int colon = field.lastIndexOf(':');
		String hex = field.substring(0, colon);
		int port = Integer.parseInt(field.substring(colon + 1), 16);
		try {
			// the address is printed as 32-bit words in host byte order
			boolean swap = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
			byte[] bytes = new byte[hex.length() / 2];
			for (int i = 0; i < bytes.length; i++) {
				int source = swap ? (i / 4) * 4 + 3 - i % 4 : i;
				bytes[i] = (byte) Integer.parseInt(hex.substring(source * 2, source * 2 + 2), 16);
			}
			return InetAddress.getByAddress(bytes).getHostAddress() + ":" + port;
		}
		catch (IOException | RuntimeException e) {
			return hex + ":" + port;
		}
	}

	private static int[] ephemeralRange() {
		List<String> lines = read("/proc/sys/net/ipv4/ip_local_port_range");
		if (lines.isEmpty()) return null;
		String[] fields = lines.get(0).trim().split("\\s+");
		if (fields.length != 2) return null;
		try {
			return new int[] { Integer.parseInt(fields[0]), Integer.parseInt(fields[1]) };
		}
		catch (NumberFormatException e) {
			return null;
		}
	}

	private static <T> String top(List<T> sockets, int count, Function<T, String> key) {
		String top = sockets.stream().collect(Collectors.groupingBy(key, Collectors.counting()))
				.entrySet().stream()
				.sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
				.limit(count)
				.map(entry -> entry.getKey() + " x " + entry.getValue())
				.collect(Collectors.joining(", "));
		return top.isEmpty() ? "none" : top;
	}

	private static String probe(InetAddress address) {
		try (ServerSocket socket = new ServerSocket(0, 1, address)) {
			return "port " + socket.getLocalPort();
		}
		catch (IOException | RuntimeException e) {
			return "failed: " + e;
		}
	}

	private static List<String> read(String path) {
		try {
			return Files.readAllLines(Path.of(path));
		}
		catch (IOException | RuntimeException e) {
			return List.of();
		}
	}
}
