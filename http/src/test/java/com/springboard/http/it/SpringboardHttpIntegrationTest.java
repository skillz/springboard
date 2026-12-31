package com.springboard.http.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.springboard.http.ApiClient;
import com.springboard.http.ApiClientException;
import com.springboard.http.ApiClientFactory;
import com.springboard.http.HttpEndpointConfig;
import com.springboard.http.StubUpstream;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The module in a booted application, as a service uses it: clients from yaml blocks, TLS through a
 * Spring Boot SSL bundle, and the request and pool metrics a service scrapes.
 */
@SpringBootTest(classes = SpringboardHttpIntegrationTest.TestHttpApplication.class, properties = {
		"spring.application.name=http-it",
		"spring.ssl.bundle.pem.upstream.truststore.certificate=classpath:tls/upstream.crt",
		"clients.secure.ssl-bundle=upstream" })
class SpringboardHttpIntegrationTest {

	record Item(long id, String name) {
	}

	private static final StubUpstream UPSTREAM = StubUpstream.httpsUnchecked();

	@SpringBootApplication
	static class TestHttpApplication {

		@Bean
		@ConfigurationProperties("clients.secure")
		HttpEndpointConfig secureEndpoint() {
			return new HttpEndpointConfig();
		}

		@Bean
		ApiClient secureApiClient(ApiClientFactory apiClients, HttpEndpointConfig secureEndpoint) {
			return apiClients.create("secure", secureEndpoint);
		}

		@Bean
		@ConfigurationProperties("clients.untrusted")
		HttpEndpointConfig untrustedEndpoint() {
			return new HttpEndpointConfig();
		}

		@Bean
		ApiClient untrustedApiClient(ApiClientFactory apiClients, HttpEndpointConfig untrustedEndpoint) {
			return apiClients.create("untrusted", untrustedEndpoint);
		}
	}

	@DynamicPropertySource
	static void upstream(DynamicPropertyRegistry registry) {
		registry.add("clients.secure.base-url", UPSTREAM::baseUrl);
		registry.add("clients.untrusted.base-url", UPSTREAM::baseUrl);
	}

	@AfterAll
	static void stop() {
		UPSTREAM.close();
	}

	@Autowired
	ApiClient secureApiClient;

	@Autowired
	ApiClient untrustedApiClient;

	@Autowired
	MeterRegistry meterRegistry;

	@Test
	void sslBundle_trustsTheUpstreamsCertificate() {
		UPSTREAM.json("/items/5", 200, "{\"id\":5,\"name\":\"five\"}");

		assertThat(secureApiClient.get("/items/{id}", 5).retrieve(Item.class)).isEqualTo(new Item(5, "five"));
	}

	@Test
	void withoutTheBundle_anUntrustedCertificateFails_asA502() {
		UPSTREAM.json("/items/5", 200, "{\"id\":5}");

		assertThatThrownBy(() -> untrustedApiClient.get("/items/{id}", 5).retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isNull());
	}

	@Test
	void requestMetrics_areTaggedByClientAndTemplate_withAHistogram() {
		UPSTREAM.json("/wallets/1", 200, "{\"id\":1}").json("/wallets/2", 200, "{\"id\":2}");

		secureApiClient.get("/wallets/{id}", 1).retrieve(Item.class);
		secureApiClient.get("/wallets/{id}", 2).retrieve(Item.class);

		Timer timer = meterRegistry.get("http.client.requests")
				.tags("client.name", "secure", "uri", "/wallets/{id}", "method", "GET", "status", "200", "outcome", "SUCCESS")
				.timer();
		assertThat(timer.count()).isEqualTo(2);
		assertThat(timer.takeSnapshot().histogramCounts()).isNotEmpty();
		assertThat(meterRegistry.find("http.client.requests").tag("uri", "/wallets/1").timers()).isEmpty();
	}

	@Test
	void failedCalls_areCountedWithTheirOutcome() {
		UPSTREAM.json("/broken", 503, "down");

		assertThatThrownBy(() -> secureApiClient.get("/broken").send()).isInstanceOf(ApiClientException.class);

		assertThat(meterRegistry.get("http.client.requests")
				.tags("client.name", "secure", "uri", "/broken", "status", "503", "outcome", "SERVER_ERROR")
				.timer().count()).isEqualTo(1);
	}

	@Test
	void poolMetrics_arePublishedPerClient() {
		UPSTREAM.json("/items/1", 200, "{\"id\":1}");
		secureApiClient.get("/items/{id}", 1).send();

		assertThat(meterRegistry.get("reactor.netty.connection.provider.max.connections").tag("name", "secure")
				.gauge().value()).isEqualTo(50);
		assertThat(meterRegistry.find("reactor.netty.connection.provider.active.connections").tag("name", "secure")
				.gauge()).isNotNull();
		assertThat(meterRegistry.find("reactor.netty.connection.provider.pending.connections").tag("name", "secure")
				.gauge()).isNotNull();
	}
}
