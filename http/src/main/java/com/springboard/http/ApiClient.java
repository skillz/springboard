package com.springboard.http;

import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestClient;

import lombok.AccessLevel;
import lombok.Getter;
import reactor.netty.resources.ConnectionProvider;

/**
 * The outbound client for one upstream provider, with its own connection pool, timeouts and base URL.
 * Build it with {@link ApiClientFactory}, one bean per provider, and use it from that provider's
 * {@code *Client}. Thread-safe; each call is an {@link ApiRequest}.
 *
 * <p>Always pass a URI template and its variables ({@code get("/wallets/{id}", id)}), never a path
 * built by concatenation: the template is the {@code uri} tag on {@code http.client.requests}, and
 * an expanded path would make every id its own time series.
 *
 * <p>Closing it (Spring does, on shutdown) closes its connection pool.
 */
public class ApiClient implements AutoCloseable {

	@Getter
	private final String name;
	private final RestClient restClient;
	@Getter(AccessLevel.PACKAGE)
	private final ConnectionProvider connectionProvider;
	private final ApiFailureTranslator failures;
	private final int errorBodyLimit;

	ApiClient(String name, RestClient restClient, ConnectionProvider connectionProvider, int errorBodyLimit) {
		this.name = name;
		this.errorBodyLimit = errorBodyLimit;
		this.restClient = restClient;
		this.connectionProvider = connectionProvider;
		this.failures = new ApiFailureTranslator(name);
	}

	public ApiRequest get(String uriTemplate, Object... uriVariables) {
		return request(HttpMethod.GET, uriTemplate, uriVariables);
	}

	public ApiRequest post(String uriTemplate, Object... uriVariables) {
		return request(HttpMethod.POST, uriTemplate, uriVariables);
	}

	public ApiRequest put(String uriTemplate, Object... uriVariables) {
		return request(HttpMethod.PUT, uriTemplate, uriVariables);
	}

	public ApiRequest patch(String uriTemplate, Object... uriVariables) {
		return request(HttpMethod.PATCH, uriTemplate, uriVariables);
	}

	public ApiRequest delete(String uriTemplate, Object... uriVariables) {
		return request(HttpMethod.DELETE, uriTemplate, uriVariables);
	}

	public ApiRequest request(HttpMethod method, String uriTemplate, Object... uriVariables) {
		return new ApiRequest(name, restClient, failures, method, errorBodyLimit, uriTemplate, uriVariables);
	}

	@Override
	public void close() {
		connectionProvider.dispose();
	}
}
