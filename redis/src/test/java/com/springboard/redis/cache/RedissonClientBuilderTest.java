package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.redisson.codec.TypedJsonJackson3Codec;
import org.redisson.config.ClusterServersConfig;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.ReplicatedServersConfig;
import org.redisson.config.SingleServerConfig;

class RedissonClientBuilderTest {

	@Test
	void defaults_failFast_oneSecondTimeouts_oneRetryAfter500ms() {
		Config config = RedissonClientBuilder.builder().uri("redis://cache:6379").config();
		SingleServerConfig single = config.useSingleServer();

		assertThat(config.isSingleConfig()).isTrue();
		assertThat(single.getAddress()).isEqualTo("redis://cache:6379");
		assertThat(single.getTimeout()).isEqualTo(1_000);
		assertThat(single.getConnectTimeout()).isEqualTo(1_000);
		assertThat(single.getRetryAttempts()).isEqualTo(1);
		assertThat(single.getRetryDelay().calcDelay(1)).isEqualTo(Duration.ofMillis(500));
		assertThat(single.getConnectionPoolSize()).isEqualTo(64);
		assertThat(single.getConnectionMinimumIdleSize()).isEqualTo(24);
		assertThat(single.getSubscriptionConnectionPoolSize()).isEqualTo(50);
		assertThat(single.getSubscriptionsPerConnection()).isEqualTo(50);
		assertThat(single.getIdleConnectionTimeout()).isEqualTo(10_000);
		assertThat(single.getClientName()).isNull();
		assertThat(config.getCodec()).isInstanceOf(TypedJsonJackson3Codec.class);
	}

	@Test
	void everySetting_isApplied() {
		Config config = RedissonClientBuilder.builder()
				.uri("redis://cache:6379")
				.applicationName("wallet-service")
				.connectionPoolSize(128)
				.connectionMinimumIdleSize(8)
				.subscriptionConnectionPoolSize(10)
				.subscriptionsPerConnection(2)
				.timeoutMs(3_000)
				.connectTimeoutMs(2_000)
				.retryAttempts(3)
				.retryIntervalMs(1_500)
				.idleConnectionTimeoutMs(20_000)
				.config();
		SingleServerConfig single = config.useSingleServer();

		assertThat(single.getClientName()).isEqualTo("wallet-service");
		assertThat(single.getConnectionPoolSize()).isEqualTo(128);
		assertThat(single.getConnectionMinimumIdleSize()).isEqualTo(8);
		assertThat(single.getSubscriptionConnectionPoolSize()).isEqualTo(10);
		assertThat(single.getSubscriptionsPerConnection()).isEqualTo(2);
		assertThat(single.getTimeout()).isEqualTo(3_000);
		assertThat(single.getConnectTimeout()).isEqualTo(2_000);
		assertThat(single.getRetryAttempts()).isEqualTo(3);
		assertThat(single.getRetryDelay().calcDelay(1)).isEqualTo(Duration.ofMillis(1_500));
		assertThat(single.getIdleConnectionTimeout()).isEqualTo(20_000);
	}

	@Test
	void smallPool_withoutMinimumIdle_idlesAtThePoolSize() {
		SingleServerConfig single = RedissonClientBuilder.builder().uri("redis://cache:6379")
				.connectionPoolSize(10).config().useSingleServer();

		assertThat(single.getConnectionPoolSize()).isEqualTo(10);
		assertThat(single.getConnectionMinimumIdleSize()).isEqualTo(10);
	}

	@Test
	void smallClusterPool_withoutMinimumIdle_idlesAtThePoolSize() {
		ClusterServersConfig cluster = RedissonClientBuilder.builder().mode("cluster")
				.uri("redis://n1:6379,redis://n2:6379").connectionPoolSize(8).config().useClusterServers();

		assertThat(cluster.getMasterConnectionMinimumIdleSize()).isEqualTo(8);
		assertThat(cluster.getSlaveConnectionMinimumIdleSize()).isEqualTo(8);
	}

	@Test
	void minimumIdleAbovePool_setExplicitly_isStillRefused() {
		assertThatThrownBy(() -> RedissonClientBuilder.builder().uri("redis://cache:6379")
				.connectionPoolSize(10).connectionMinimumIdleSize(20).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("connectionMinimumIdleSize");
	}

	@Test
	void clusterMode_splitsTheNodes_andSizesMasterAndReplicaPools() {
		Config config = RedissonClientBuilder.builder()
				.mode("cluster")
				.uri("redis://n1:6379,redis://n2:6379")
				.readMode(ReadMode.SLAVE)
				.applicationName("wallet-service")
				.config();
		ClusterServersConfig cluster = config.useClusterServers();

		assertThat(config.isClusterConfig()).isTrue();
		assertThat(cluster.getNodeAddresses()).containsExactly("redis://n1:6379", "redis://n2:6379");
		assertThat(cluster.getReadMode()).isEqualTo(ReadMode.SLAVE);
		assertThat(cluster.getMasterConnectionPoolSize()).isEqualTo(64);
		assertThat(cluster.getSlaveConnectionPoolSize()).isEqualTo(64);
		assertThat(cluster.getTimeout()).isEqualTo(1_000);
		assertThat(cluster.getClientName()).isEqualTo("wallet-service");
	}

	@Test
	void replicatedMode_splitsTheNodes() {
		Config config = RedissonClientBuilder.builder()
				.mode("replicated")
				.uri("redis://a:6379,redis://b:6379")
				.config();
		ReplicatedServersConfig replicated = config.useReplicatedServers();

		assertThat(replicated.getNodeAddresses()).containsExactly("redis://a:6379", "redis://b:6379");
		assertThat(replicated.getReadMode()).isEqualTo(ReadMode.MASTER);
		assertThat(replicated.getRetryAttempts()).isEqualTo(1);
	}

	@Test
	void blankUri_isRefused() {
		assertThatThrownBy(() -> RedissonClientBuilder.builder().uri(" ").build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("uri");
	}
}
