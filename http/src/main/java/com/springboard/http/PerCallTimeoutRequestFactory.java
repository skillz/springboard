package com.springboard.http;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ReactorClientHttpRequestFactory;

import io.netty.handler.timeout.WriteTimeoutHandler;
import reactor.netty.http.client.HttpClient;

/**
 * Creates requests on the client's Reactor Netty {@link HttpClient}, with the client's response timeout
 * or the current call's when {@link ApiRequest#timeout(Duration)} set one. The same value bounds each
 * write of the request, so a longer timeout for a large upload covers sending it too. RestClient creates the request on
 * the calling thread, so a {@link ScopedValue} carries the timeout there without a parameter. A
 * per-call {@code HttpClient} shares the client's connection pool; one is kept per distinct timeout,
 * up to {@link #MAX_CACHED_TIMEOUTS}, since copying the client's configuration on every call costs
 * about a tenth of the throughput.
 *
 * <p>Request bodies are written on virtual threads; Spring's default is Reactor's bounded elastic
 * pool, which caps concurrent body writes at ten per core.
 */
class PerCallTimeoutRequestFactory implements ClientHttpRequestFactory {

	/** The current call's response timeout; bound to {@code null} for the client's own. */
	static final ScopedValue<Duration> RESPONSE_TIMEOUT = ScopedValue.newInstance();

	static final int MAX_CACHED_TIMEOUTS = 16;
	static final String WRITE_TIMEOUT_HANDLER = "springboard.writeTimeout";

	private final HttpClient httpClient;
	private final Executor bodyWriter;
	private final ReactorClientHttpRequestFactory defaultFactory;
	private final Map<Duration, ReactorClientHttpRequestFactory> perCallFactories = new ConcurrentHashMap<>();

	PerCallTimeoutRequestFactory(HttpClient httpClient, Duration responseTimeout, String clientName) {
		this.httpClient = httpClient;
		ThreadFactory threads = Thread.ofVirtual().name("springboard-http-" + clientName + "-body").factory();
		this.bodyWriter = task -> threads.newThread(task).start();
		this.defaultFactory = newFactory(responseTimeout);
	}

	@Override
	public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) throws IOException {
		Duration timeout = RESPONSE_TIMEOUT.isBound() ? RESPONSE_TIMEOUT.get() : null;
		ReactorClientHttpRequestFactory factory = timeout == null ? defaultFactory : factoryFor(timeout);
		return factory.createRequest(uri, httpMethod);
	}

	/** Past {@link #MAX_CACHED_TIMEOUTS} distinct values (a timeout computed per call), a factory per call. */
	ReactorClientHttpRequestFactory factoryFor(Duration timeout) {
		ReactorClientHttpRequestFactory cached = perCallFactories.get(timeout);
		if (cached != null) {
			return cached;
		}
		ReactorClientHttpRequestFactory created = newFactory(timeout);
		if (perCallFactories.size() < MAX_CACHED_TIMEOUTS) {
			ReactorClientHttpRequestFactory raced = perCallFactories.putIfAbsent(timeout, created);
			return raced == null ? created : raced;
		}
		return created;
	}

	/** Reactor Netty removes the write-timeout handler when the connection goes back to the pool. */
	private ReactorClientHttpRequestFactory newFactory(Duration timeout) {
		HttpClient client = httpClient.responseTimeout(timeout)
				.doOnRequest((request, connection) -> connection.addHandlerLast(WRITE_TIMEOUT_HANDLER,
						new WriteTimeoutHandler(timeout.toMillis(), TimeUnit.MILLISECONDS)));
		ReactorClientHttpRequestFactory factory = new ReactorClientHttpRequestFactory(client);
		factory.setExecutor(bodyWriter);
		return factory;
	}
}
