package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

class WorkerConnectionBudgetTest {

	private final WorkerConnectionBudget budget = new WorkerConnectionBudget();

	private RedissonClient singleServer(int poolSize) {
		Config config = new Config();
		config.useSingleServer().setAddress("redis://localhost:6379").setConnectionPoolSize(poolSize);
		RedissonClient client = mock(RedissonClient.class);
		when(client.getConfig()).thenReturn(config);
		return client;
	}

	@Test
	void concurrencyThatLeavesAQuarterOfThePoolFree_fits() {
		assertThat(budget.reserve(singleServer(64), 48)).isEmpty();
	}

	@Test
	void concurrencyEatingIntoTheHeadroom_warns_withWhatToChange() {
		assertThat(budget.reserve(singleServer(64), 49)).hasValueSatisfying(warning -> assertThat(warning)
				.contains("49 blocking fetchers", "pool of 64", "leaving 15", "Raise connection-pool-size above 65"));
	}

	@Test
	void queuesOnTheSameClientAddUp_andAReleaseGivesTheirShareBack() {
		RedissonClient client = singleServer(64);
		assertThat(budget.reserve(client, 16)).isEmpty();
		assertThat(budget.reserve(client, 16)).isEmpty();
		assertThat(budget.reserve(client, 16)).isEmpty();
		assertThat(budget.reserve(client, 16)).as("4 x 16 on one pool of 64").isPresent();

		budget.release(client, 16);
		assertThat(budget.fetchers(client)).isEqualTo(48);
	}

	@Test
	void differentClients_areCountedApart() {
		RedissonClient cache = singleServer(64);
		RedissonClient queue = singleServer(64);
		budget.reserve(cache, 40);
		assertThat(budget.reserve(queue, 40)).isEmpty();
	}

	@Test
	void aSmallPool_keepsAtLeastEightFree() {
		assertThat(budget.reserve(singleServer(16), 8)).isEmpty();
		assertThat(budget.reserve(singleServer(16), 9)).isPresent();
	}

	@Test
	void clusterAndSentinel_useTheMasterPool() {
		Config cluster = new Config();
		cluster.useClusterServers().addNodeAddress("redis://localhost:7000").setMasterConnectionPoolSize(32);
		RedissonClient clusterClient = mock(RedissonClient.class);
		when(clusterClient.getConfig()).thenReturn(cluster);

		Config sentinel = new Config();
		sentinel.useSentinelServers().setMasterName("m").addSentinelAddress("redis://localhost:26379").setMasterConnectionPoolSize(32);
		RedissonClient sentinelClient = mock(RedissonClient.class);
		when(sentinelClient.getConfig()).thenReturn(sentinel);

		assertThat(budget.reserve(clusterClient, 30)).isPresent();
		assertThat(budget.reserve(sentinelClient, 30)).isPresent();
	}

	@Test
	void aClientWithoutAReadableConfig_isNotWarnedAbout() {
		assertThat(budget.reserve(mock(RedissonClient.class), 1_000)).isEmpty();
	}
}
