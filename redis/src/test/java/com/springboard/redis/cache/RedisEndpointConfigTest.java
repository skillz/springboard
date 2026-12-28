package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.redisson.config.ClusterServersConfig;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SingleServerConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class RedisEndpointConfigTest {

	@Configuration
	@EnableConfigurationProperties
	static class MessagingEndpoint {

		@Bean
		@ConfigurationProperties("messaging")
		RedisEndpointConfig messagingEndpoint() {
			return new RedisEndpointConfig();
		}
	}

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withUserConfiguration(MessagingEndpoint.class);

	@Test
	void yamlBlock_bindsUnderTheServicesPrefix_andEverySettingReachesTheClient() {
		runner.withPropertyValues(
						"messaging.mode=standalone",
						"messaging.uri=redis://events:6379",
						"messaging.connection-pool-size=5",
						"messaging.connection-minimum-idle-size=1",
						"messaging.subscription-connection-pool-size=12",
						"messaging.subscriptions-per-connection=3",
						"messaging.timeout-ms=3000",
						"messaging.connect-timeout-ms=2000",
						"messaging.retry-attempts=3",
						"messaging.retry-interval-ms=1000",
						"messaging.idle-connection-timeout-ms=20000")
				.run(context -> {
					Config config = RedissonClientBuilder.from(context.getBean(RedisEndpointConfig.class))
							.applicationName("live-service").config();
					SingleServerConfig single = config.useSingleServer();

					assertThat(single.getAddress()).isEqualTo("redis://events:6379");
					assertThat(single.getClientName()).isEqualTo("live-service");
					assertThat(single.getConnectionPoolSize()).isEqualTo(5);
					assertThat(single.getConnectionMinimumIdleSize()).isEqualTo(1);
					assertThat(single.getSubscriptionConnectionPoolSize()).isEqualTo(12);
					assertThat(single.getSubscriptionsPerConnection()).isEqualTo(3);
					assertThat(single.getTimeout()).isEqualTo(3_000);
					assertThat(single.getConnectTimeout()).isEqualTo(2_000);
					assertThat(single.getRetryAttempts()).isEqualTo(3);
					assertThat(single.getRetryDelay().calcDelay(1)).isEqualTo(Duration.ofMillis(1_000));
					assertThat(single.getIdleConnectionTimeout()).isEqualTo(20_000);
				});
	}

	@Test
	void onlyUri_keepsEveryBuilderDefault() {
		runner.withPropertyValues("messaging.uri=redis://events:6379").run(context -> {
			SingleServerConfig fromEndpoint = RedissonClientBuilder.from(context.getBean(RedisEndpointConfig.class))
					.config().useSingleServer();
			SingleServerConfig defaults = RedissonClientBuilder.builder().uri("redis://events:6379")
					.config().useSingleServer();

			assertThat(fromEndpoint.getConnectionPoolSize()).isEqualTo(defaults.getConnectionPoolSize());
			assertThat(fromEndpoint.getConnectionMinimumIdleSize()).isEqualTo(defaults.getConnectionMinimumIdleSize());
			assertThat(fromEndpoint.getSubscriptionConnectionPoolSize()).isEqualTo(defaults.getSubscriptionConnectionPoolSize());
			assertThat(fromEndpoint.getSubscriptionsPerConnection()).isEqualTo(defaults.getSubscriptionsPerConnection());
			assertThat(fromEndpoint.getTimeout()).isEqualTo(defaults.getTimeout());
			assertThat(fromEndpoint.getConnectTimeout()).isEqualTo(defaults.getConnectTimeout());
			assertThat(fromEndpoint.getRetryAttempts()).isEqualTo(defaults.getRetryAttempts());
			assertThat(fromEndpoint.getRetryDelay().calcDelay(1)).isEqualTo(defaults.getRetryDelay().calcDelay(1));
			assertThat(fromEndpoint.getIdleConnectionTimeout()).isEqualTo(defaults.getIdleConnectionTimeout());
		});
	}

	@Test
	void clusterBlock_splitsTheNodes_andTakesTheReadMode() {
		runner.withPropertyValues(
						"messaging.mode=cluster",
						"messaging.uri=redis://node1:6379,redis://node2:6379",
						"messaging.read-mode=MASTER_SLAVE")
				.run(context -> {
					ClusterServersConfig cluster = RedissonClientBuilder.from(context.getBean(RedisEndpointConfig.class))
							.config().useClusterServers();

					assertThat(cluster.getNodeAddresses()).containsExactly("redis://node1:6379", "redis://node2:6379");
					assertThat(cluster.getReadMode()).isEqualTo(ReadMode.MASTER_SLAVE);
				});
	}

	@Test
	void missingUri_failsStartup() {
		runner.withPropertyValues("messaging.connection-pool-size=5")
				.run(context -> assertThat(context).hasFailed()
						.getFailure().rootCause().hasMessageContaining("uri"));
	}

	@Test
	void unknownMode_failsStartup() {
		runner.withPropertyValues("messaging.uri=redis://events:6379", "messaging.mode=sentinel")
				.run(context -> assertThat(context).hasFailed()
						.getFailure().rootCause().hasMessageContaining("mode"));
	}

	@Test
	void zeroPool_failsStartup() {
		runner.withPropertyValues("messaging.uri=redis://events:6379", "messaging.connection-pool-size=0")
				.run(context -> assertThat(context).hasFailed()
						.getFailure().rootCause().hasMessageContaining("connectionPoolSize"));
	}
}
