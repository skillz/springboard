package com.springboard.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

/**
 * An upstream for tests on the JDK's HTTP server: each path answers with a canned response, optionally
 * after a delay, and the last request's headers and body are kept for assertions.
 */
public class StubUpstream implements AutoCloseable {

	public record Reply(int status, String body, Map<String, String> headers, Duration delay, boolean chunked) {
	}

	private final HttpServer server;
	private final Map<String, Reply> replies = new ConcurrentHashMap<>();
	public volatile Headers lastHeaders;
	public volatile String lastBody;
	/** The client ports seen, one per TCP connection: a pooled client keeps reusing one. */
	public final Set<Integer> clientPorts = ConcurrentHashMap.newKeySet();

	private StubUpstream(HttpServer server) {
		this.server = server;
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/", this::handle);
		server.start();
	}

	public static StubUpstream http() throws IOException {
		return new StubUpstream(HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0));
	}

	/** HTTPS with the self-signed {@code tls/upstream.p12} certificate (CN=localhost). */
	public static StubUpstream https() throws Exception {
		KeyStore keyStore = KeyStore.getInstance("PKCS12");
		try (InputStream in = StubUpstream.class.getResourceAsStream("/tls/upstream.p12")) {
			keyStore.load(in, "changeit".toCharArray());
		}
		KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
		keys.init(keyStore, "changeit".toCharArray());
		SSLContext ssl = SSLContext.getInstance("TLS");
		ssl.init(keys.getKeyManagers(), null, null);
		HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setHttpsConfigurator(new HttpsConfigurator(ssl));
		return new StubUpstream(server);
	}

	/** {@link #https()} for a static initializer. */
	public static StubUpstream httpsUnchecked() {
		try {
			return https();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	public String baseUrl() {
		String scheme = server instanceof HttpsServer ? "https" : "http";
		return scheme + "://localhost:" + server.getAddress().getPort();
	}

	public StubUpstream json(String path, int status, String body) {
		return reply(path, new Reply(status, body, Map.of("Content-Type", "application/json"), Duration.ZERO, false));
	}

	public StubUpstream reply(String path, Reply reply) {
		replies.put(path, reply);
		return this;
	}

	private void handle(HttpExchange exchange) throws IOException {
		clientPorts.add(exchange.getRemoteAddress().getPort());
		lastHeaders = exchange.getRequestHeaders();
		lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		Reply reply = replies.get(exchange.getRequestURI().getPath());
		if (reply == null) {
			reply = new Reply(404, "", Map.of(), Duration.ZERO, false);
		}
		try {
			Thread.sleep(reply.delay());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		reply.headers().forEach(exchange.getResponseHeaders()::set);
		byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
		long length = body.length == 0 ? -1 : reply.chunked() ? 0 : body.length;
		try {
			exchange.sendResponseHeaders(reply.status(), length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
		} catch (IOException clientWentAway) {
			// the client timed out or closed the connection; nothing to answer
		}
	}

	@Override
	public void close() {
		server.stop(0);
	}
}
