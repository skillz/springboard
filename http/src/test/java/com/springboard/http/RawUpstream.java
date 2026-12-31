package com.springboard.http;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A socket-level upstream for the failures a real HTTP server won't produce on demand: a body that stalls,
 * stops halfway, never ends, or a peer that never reads the request. Each connection runs {@link Script}
 * on a virtual thread; a script that throws just drops the connection.
 */
class RawUpstream implements AutoCloseable {

	@FunctionalInterface
	interface Script {
		void serve(Socket socket) throws Exception;
	}

	private final ServerSocket server;
	private final AtomicInteger connections = new AtomicInteger();

	RawUpstream(Script script) throws IOException {
		server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		Thread.ofVirtual().start(() -> {
			while (!server.isClosed()) {
				try {
					Socket socket = server.accept();
					connections.incrementAndGet();
					Thread.ofVirtual().start(() -> {
						try (socket) {
							script.serve(socket);
						} catch (Exception dropped) {
							// the client went away or the script ended the connection
						}
					});
				} catch (IOException closed) {
					return;
				}
			}
		});
	}

	String baseUrl() {
		return "http://127.0.0.1:" + server.getLocalPort();
	}

	int connections() {
		return connections.get();
	}

	/** Reads the request line and headers, leaving any body unread. */
	static void readHead(Socket socket) throws IOException {
		BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
		String line;
		while ((line = in.readLine()) != null && !line.isEmpty()) {
			// skip
		}
	}

	static void write(Socket socket, String text) throws IOException {
		OutputStream out = socket.getOutputStream();
		out.write(text.getBytes(StandardCharsets.ISO_8859_1));
		out.flush();
	}

	/** Sends one chunk of a chunked body. */
	static void chunk(Socket socket, byte[] data) throws IOException {
		OutputStream out = socket.getOutputStream();
		out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
		out.write(data);
		out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
		out.flush();
	}

	@Override
	public void close() throws IOException {
		server.close();
	}
}
