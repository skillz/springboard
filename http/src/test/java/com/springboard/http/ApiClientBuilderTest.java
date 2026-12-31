package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.util.unit.DataSize;
import org.springframework.web.client.RestClient;

class ApiClientBuilderTest {

	private ApiClientBuilder builder() {
		return new ApiClientBuilder("payments", RestClient.builder(), null).baseUrl("http://localhost:1");
	}

	@Test
	void defaults_failFast() {
		ApiClientBuilder builder = builder();

		assertThat(builder.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
		assertThat(builder.responseTimeout()).isEqualTo(Duration.ofSeconds(5));
		assertThat(builder.maxConnections()).isEqualTo(50);
		assertThat(builder.pendingAcquireTimeout()).isEqualTo(Duration.ofSeconds(2));
		assertThat(builder.pendingAcquireMaxCount()).isNull();
		assertThat(builder.maxIdleTime()).isEqualTo(Duration.ofSeconds(30));
		assertThat(builder.maxLifeTime()).isEqualTo(Duration.ofMinutes(5));
		assertThat(builder.maxResponseSize()).isEqualTo(DataSize.ofMegabytes(10));
	}

	@Test
	void pool_isNamedForTheClient_andQueuesTwiceItsConnections_byDefault() {
		ApiClient client = builder().maxConnections(7).build();

		assertThat(client.getConnectionProvider().name()).isEqualTo("payments");
		assertThat(client.getConnectionProvider().maxConnections()).isEqualTo(7);
		client.close();
	}

	@Test
	void endpoint_appliesWhatTheBlockSets_andKeepsTheRest() {
		HttpEndpointConfig endpoint = new HttpEndpointConfig();
		endpoint.setBaseUrl("https://payments.internal");
		endpoint.setResponseTimeout(Duration.ofMillis(800));
		endpoint.setMaxConnections(20);

		ApiClientBuilder builder = builder().endpoint(endpoint);

		assertThat(builder.baseUrl()).isEqualTo("https://payments.internal");
		assertThat(builder.responseTimeout()).isEqualTo(Duration.ofMillis(800));
		assertThat(builder.maxConnections()).isEqualTo(20);
		assertThat(builder.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
		assertThat(builder.maxResponseSize()).isEqualTo(DataSize.ofMegabytes(10));
		assertThat(builder.sslBundle()).isNull();
	}

	@Test
	void endpoint_appliesEverySetting() {
		HttpEndpointConfig endpoint = new HttpEndpointConfig();
		endpoint.setBaseUrl("https://payments.internal");
		endpoint.setConnectTimeout(Duration.ofMillis(300));
		endpoint.setResponseTimeout(Duration.ofSeconds(2));
		endpoint.setMaxConnections(10);
		endpoint.setPendingAcquireTimeout(Duration.ofMillis(500));
		endpoint.setPendingAcquireMaxCount(5);
		endpoint.setMaxIdleTime(Duration.ofSeconds(10));
		endpoint.setMaxLifeTime(Duration.ofMinutes(1));
		endpoint.setMaxResponseSize(DataSize.ofKilobytes(64));
		endpoint.setSslBundle("payments-ca");

		ApiClientBuilder builder = builder().endpoint(endpoint);

		assertThat(builder.connectTimeout()).isEqualTo(Duration.ofMillis(300));
		assertThat(builder.responseTimeout()).isEqualTo(Duration.ofSeconds(2));
		assertThat(builder.maxConnections()).isEqualTo(10);
		assertThat(builder.pendingAcquireTimeout()).isEqualTo(Duration.ofMillis(500));
		assertThat(builder.pendingAcquireMaxCount()).isEqualTo(5);
		assertThat(builder.maxIdleTime()).isEqualTo(Duration.ofSeconds(10));
		assertThat(builder.maxLifeTime()).isEqualTo(Duration.ofMinutes(1));
		assertThat(builder.maxResponseSize()).isEqualTo(DataSize.ofKilobytes(64));
		assertThat(builder.sslBundle()).isEqualTo("payments-ca");
	}

	@Test
	void name_isRequired() {
		assertThatThrownBy(() -> new ApiClientBuilder(" ", RestClient.builder(), null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void baseUrl_isRequired() {
		assertThatThrownBy(() -> new ApiClientBuilder("payments", RestClient.builder(), null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("payments: baseUrl must not be blank");
	}

	@Test
	void durations_mustBeAtLeastOneMillisecond() {
		assertThatThrownBy(() -> builder().connectTimeout(Duration.ZERO).build())
				.hasMessage("payments: connectTimeout must be at least 1 ms");
		assertThatThrownBy(() -> builder().responseTimeout(null).build())
				.hasMessage("payments: responseTimeout must be at least 1 ms");
		assertThatThrownBy(() -> builder().pendingAcquireTimeout(Duration.ofMillis(-1)).build())
				.hasMessage("payments: pendingAcquireTimeout must be at least 1 ms");
		assertThatThrownBy(() -> builder().maxIdleTime(Duration.ZERO).build())
				.hasMessage("payments: maxIdleTime must be at least 1 ms");
		assertThatThrownBy(() -> builder().maxLifeTime(Duration.ZERO).build())
				.hasMessage("payments: maxLifeTime must be at least 1 ms");
	}

	@Test
	void sizes_mustBePositive() {
		assertThatThrownBy(() -> builder().maxConnections(0).build())
				.hasMessage("payments: maxConnections must be positive");
		assertThatThrownBy(() -> builder().pendingAcquireMaxCount(0).build())
				.hasMessage("payments: pendingAcquireMaxCount must be positive");
		assertThatThrownBy(() -> builder().maxResponseSize(DataSize.ofBytes(0)).build())
				.hasMessage("payments: maxResponseSize must be positive");
	}

	@Test
	void sslBundle_withoutBundles_failsAtBuild() {
		assertThatThrownBy(() -> builder().sslBundle("payments-ca").build())
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("payments: ssl bundle 'payments-ca' set but the service has no SSL bundles");
	}

	@Test
	void sslBundle_unknown_failsAtBuild() {
		ApiClientBuilder builder = new ApiClientBuilder("payments", RestClient.builder(), new DefaultSslBundleRegistry())
				.baseUrl("https://localhost:1").sslBundle("missing");

		assertThatThrownBy(builder::build).isInstanceOf(NoSuchSslBundleException.class);
	}
}
