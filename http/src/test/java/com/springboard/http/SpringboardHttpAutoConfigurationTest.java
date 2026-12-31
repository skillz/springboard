package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

class SpringboardHttpAutoConfigurationTest {

	private StubUpstream upstream;

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(RestClientAutoConfiguration.class, SpringboardHttpAutoConfiguration.class));

	@BeforeEach
	void start() throws Exception {
		upstream = StubUpstream.http().json("/ping", 200, "{}");
	}

	@AfterEach
	void stop() {
		upstream.close();
	}

	@Configuration
	@EnableConfigurationProperties
	static class PaymentsClientConfig {

		@Bean
		@ConfigurationProperties("clients.payments")
		HttpEndpointConfig paymentsEndpoint() {
			return new HttpEndpointConfig();
		}

		@Bean
		ApiClient paymentsApiClient(ApiClientFactory apiClients, HttpEndpointConfig paymentsEndpoint) {
			return apiClients.create("payments", paymentsEndpoint);
		}
	}

	@Configuration
	static class CallerHeaderCustomizer {

		@Bean
		RestClientCustomizer callerHeader() {
			return builder -> builder.defaultHeader("X-Caller", "cashier");
		}
	}

	@Configuration
	static class OwnFactory {

		@Bean
		ApiClientFactory ownApiClientFactory(ObjectProvider<RestClient.Builder> builders, ObjectProvider<SslBundles> bundles) {
			return new ApiClientFactory(builders, bundles);
		}
	}

	@Test
	void factory_isAutoConfigured_andCreatesNoClientItself() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(ApiClientFactory.class);
			assertThat(context).doesNotHaveBean(ApiClient.class);
		});
	}

	@Test
	void servicesOwnFactory_wins() {
		runner.withUserConfiguration(OwnFactory.class).run(context -> {
			assertThat(context.getBeansOfType(ApiClientFactory.class)).containsOnlyKeys("ownApiClientFactory");
		});
	}

	@Test
	void yamlBlock_buildsTheClient_andBootsCustomizersApply() {
		runner.withUserConfiguration(PaymentsClientConfig.class, CallerHeaderCustomizer.class)
				.withPropertyValues("clients.payments.base-url=" + upstream.baseUrl(),
						"clients.payments.response-timeout=750ms",
						"clients.payments.max-connections=8",
						"clients.payments.max-response-size=64KB")
				.run(context -> {
					HttpEndpointConfig endpoint = context.getBean(HttpEndpointConfig.class);
					assertThat(endpoint.getResponseTimeout()).hasMillis(750);
					assertThat(endpoint.getMaxResponseSize().toKilobytes()).isEqualTo(64);

					ApiClient client = context.getBean(ApiClient.class);
					client.get("/ping").send();

					assertThat(client.getName()).isEqualTo("payments");
					assertThat(client.getConnectionProvider().maxConnections()).isEqualTo(8);
					assertThat(upstream.lastHeaders.getFirst("X-Caller")).isEqualTo("cashier");
				});
	}

	@Test
	void yamlBlock_withoutBaseUrl_failsStartup() {
		runner.withUserConfiguration(PaymentsClientConfig.class)
				.withPropertyValues("clients.payments.max-connections=8")
				.run(context -> assertThat(context).hasFailed()
						.getFailure().rootCause().hasMessageContaining("baseUrl"));
	}

	@Test
	void yamlBlock_withANonPositivePool_failsStartup() {
		runner.withUserConfiguration(PaymentsClientConfig.class)
				.withPropertyValues("clients.payments.base-url=http://localhost:1", "clients.payments.max-connections=0")
				.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void contextClose_closesTheClientsPool() {
		AtomicReference<ApiClient> client = new AtomicReference<>();

		runner.withUserConfiguration(PaymentsClientConfig.class)
				.withPropertyValues("clients.payments.base-url=" + upstream.baseUrl())
				.run(context -> client.set(context.getBean(ApiClient.class)));

		assertThat(client.get().getConnectionProvider().isDisposed()).isTrue();
	}

	@Test
	void withoutBootsRestClientBuilder_theFactoryFallsBackToAPlainOne() {
		new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(SpringboardHttpAutoConfiguration.class))
				.withUserConfiguration(PaymentsClientConfig.class)
				.withPropertyValues("clients.payments.base-url=" + upstream.baseUrl())
				.run(context -> {
					context.getBean(ApiClient.class).get("/ping").send();
					assertThat(upstream.lastHeaders.containsKey("X-Caller")).isFalse();
				});
	}
}
