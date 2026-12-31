package com.springboard.http;

import java.time.Duration;

import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.boot.http.client.ReactorHttpClientBuilder;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.util.unit.DataSize;
import org.springframework.web.client.RestClient;

import com.google.common.base.Preconditions;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * Builds an {@link ApiClient}: a RestClient on its own Reactor Netty connection pool. Get one from
 * {@link ApiClientFactory#builder(String)}. Every setting has a fail-fast default, so only
 * {@link #baseUrl(String)} is required:
 *
 * <ul>
 * <li>{@code connectTimeout} 1 s, {@code responseTimeout} 5 s;</li>
 * <li>{@code maxConnections} 50, {@code pendingAcquireTimeout} 2 s, {@code pendingAcquireMaxCount}
 * twice {@code maxConnections};</li>
 * <li>{@code maxIdleTime} 30 s (under a load balancer's 60 s idle timeout), {@code maxLifeTime} 5 min
 * (so DNS changes are picked up);</li>
 * <li>{@code maxResponseSize} 10 MB; an error response is read up to 64 KB.</li>
 * </ul>
 *
 * <p>Each write of the request must also finish within {@code responseTimeout} (or the call's own
 * {@link ApiRequest#timeout}), so an upstream that stops reading a large body fails the call instead
 * of holding it and a connection.
 *
 * <p>Redirects are not followed. TLS uses the JDK trust store unless {@link #sslBundle(String)} names
 * a Spring Boot SSL bundle; validation is never turned off.
 */
@Setter
@Getter(AccessLevel.PACKAGE)
@Accessors(fluent = true, chain = true)
public class ApiClientBuilder {

	static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(1);
	static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(5);
	static final int DEFAULT_MAX_CONNECTIONS = 50;
	static final Duration DEFAULT_PENDING_ACQUIRE_TIMEOUT = Duration.ofSeconds(2);
	static final Duration DEFAULT_MAX_IDLE_TIME = Duration.ofSeconds(30);
	static final Duration DEFAULT_MAX_LIFE_TIME = Duration.ofMinutes(5);
	static final DataSize DEFAULT_MAX_RESPONSE_SIZE = DataSize.ofMegabytes(10);
	static final Duration EVICT_INTERVAL = Duration.ofSeconds(30);
	/** How much of an error response is read: enough for any error document, not a whole HTML error page. */
	static final int MAX_ERROR_BODY_BYTES = 64 * 1024;

	@Setter(AccessLevel.NONE)
	private final String name;
	@Setter(AccessLevel.NONE)
	private final RestClient.Builder restClientBuilder;
	@Setter(AccessLevel.NONE)
	private final SslBundles sslBundles;

	private String baseUrl;
	private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
	private Duration responseTimeout = DEFAULT_RESPONSE_TIMEOUT;
	private int maxConnections = DEFAULT_MAX_CONNECTIONS;
	private Duration pendingAcquireTimeout = DEFAULT_PENDING_ACQUIRE_TIMEOUT;
	/** {@code null} means twice {@code maxConnections}. */
	private Integer pendingAcquireMaxCount;
	private Duration maxIdleTime = DEFAULT_MAX_IDLE_TIME;
	private Duration maxLifeTime = DEFAULT_MAX_LIFE_TIME;
	private DataSize maxResponseSize = DEFAULT_MAX_RESPONSE_SIZE;
	private String sslBundle;

	/**
	 * @param name the provider's name: the connection pool's name and the {@code client.name} tag
	 * @param restClientBuilder a fresh builder (Spring Boot's prototype bean, or {@code RestClient.builder()})
	 * @param sslBundles Spring Boot's bundles, or {@code null} when the service has none
	 */
	public ApiClientBuilder(String name, RestClient.Builder restClientBuilder, SslBundles sslBundles) {
		Preconditions.checkArgument(StringUtils.isNotBlank(name), "name must not be blank");
		this.name = name;
		this.restClientBuilder = restClientBuilder;
		this.sslBundles = sslBundles;
	}

	/** Applies every setting the yaml block sets; the rest keep their current value. */
	public ApiClientBuilder endpoint(HttpEndpointConfig endpoint) {
		baseUrl = endpoint.getBaseUrl();
		if (endpoint.getConnectTimeout() != null) {
			connectTimeout = endpoint.getConnectTimeout();
		}
		if (endpoint.getResponseTimeout() != null) {
			responseTimeout = endpoint.getResponseTimeout();
		}
		if (endpoint.getMaxConnections() != null) {
			maxConnections = endpoint.getMaxConnections();
		}
		if (endpoint.getPendingAcquireTimeout() != null) {
			pendingAcquireTimeout = endpoint.getPendingAcquireTimeout();
		}
		if (endpoint.getPendingAcquireMaxCount() != null) {
			pendingAcquireMaxCount = endpoint.getPendingAcquireMaxCount();
		}
		if (endpoint.getMaxIdleTime() != null) {
			maxIdleTime = endpoint.getMaxIdleTime();
		}
		if (endpoint.getMaxLifeTime() != null) {
			maxLifeTime = endpoint.getMaxLifeTime();
		}
		if (endpoint.getMaxResponseSize() != null) {
			maxResponseSize = endpoint.getMaxResponseSize();
		}
		if (endpoint.getSslBundle() != null) {
			sslBundle = endpoint.getSslBundle();
		}
		return this;
	}

	public ApiClient build() {
		validate();
		ConnectionProvider pool = connectionProvider();
		HttpClient httpClient = new ReactorHttpClientBuilder()
				.withHttpClientFactory(() -> HttpClient.create(pool))
				.build(HttpClientSettings.defaults()
						.withTimeouts(connectTimeout, responseTimeout)
						.withRedirects(HttpRedirects.DONT_FOLLOW)
						.withSslBundle(resolveSslBundle()));
		RestClient restClient = restClientBuilder
				.baseUrl(baseUrl)
				.requestFactory(new PerCallTimeoutRequestFactory(httpClient, responseTimeout, name))
				.requestInterceptor(new CustomHeadersInterceptor())
				.requestInterceptor(new ResponseSizeLimitInterceptor(maxResponseSize.toBytes()))
				.observationConvention(new ApiClientObservationConvention(name))
				.build();
		return new ApiClient(name, restClient, pool, (int) Math.min(MAX_ERROR_BODY_BYTES, maxResponseSize.toBytes()));
	}

	/** {@code metrics(true)} publishes the pool's gauges and acquire timer to Micrometer's global registry. */
	private ConnectionProvider connectionProvider() {
		return ConnectionProvider.builder(name)
				.maxConnections(maxConnections)
				.pendingAcquireTimeout(pendingAcquireTimeout)
				.pendingAcquireMaxCount(pendingAcquireMaxCount == null ? 2 * maxConnections : pendingAcquireMaxCount)
				.maxIdleTime(maxIdleTime)
				.maxLifeTime(maxLifeTime)
				.evictInBackground(EVICT_INTERVAL)
				.metrics(true)
				.build();
	}

	private SslBundle resolveSslBundle() {
		if (sslBundle == null) {
			return null;
		}
		Preconditions.checkState(sslBundles != null, "%s: ssl bundle '%s' set but the service has no SSL bundles",
				name, sslBundle);
		return sslBundles.getBundle(sslBundle);
	}

	private void validate() {
		Preconditions.checkArgument(StringUtils.isNotBlank(baseUrl), "%s: baseUrl must not be blank", name);
		requirePositive("connectTimeout", connectTimeout);
		requirePositive("responseTimeout", responseTimeout);
		requirePositive("pendingAcquireTimeout", pendingAcquireTimeout);
		requirePositive("maxIdleTime", maxIdleTime);
		requirePositive("maxLifeTime", maxLifeTime);
		Preconditions.checkArgument(maxConnections > 0, "%s: maxConnections must be positive", name);
		Preconditions.checkArgument(pendingAcquireMaxCount == null || pendingAcquireMaxCount > 0,
				"%s: pendingAcquireMaxCount must be positive", name);
		Preconditions.checkArgument(maxResponseSize != null && maxResponseSize.toBytes() > 0,
				"%s: maxResponseSize must be positive", name);
	}

	private void requirePositive(String setting, Duration value) {
		Preconditions.checkArgument(value != null && value.toMillis() >= 1, "%s: %s must be at least 1 ms", name, setting);
	}
}
