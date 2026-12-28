package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * With the builder's defaults, a command against a Redis that stops answering gives up in about
 * 2.5 s (1 s timeout, 500 ms, one 1 s retry) instead of holding the caller, and the client recovers
 * once Redis answers again. Uses its own Redis, which it pauses.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisFailFastIntegrationTest {

	@Container
	private static final GenericContainer<?> REDIS =
			new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

	@Test
	void hungRedis_failsTheCallInAbout2Point5s_andRecovers() {
		RedissonClient client = RedissonClientBuilder.builder()
				.uri("redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379))
				.build();
		RedisClient redis = new RedisClient(client);
		try {
			redis.setInBucket("Data:failfast", "before");
			REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
			long started = System.nanoTime();
			try {
				assertThatThrownBy(() -> redis.getFromBucket("Data:failfast", String.class))
						.isInstanceOf(RedisException.class);
				long tookMs = (System.nanoTime() - started) / 1_000_000;
				assertThat(tookMs).as("gave up after %d ms", tookMs).isBetween(2_000L, 4_000L);
			} finally {
				REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
			}

			assertThat(redis.getFromBucket("Data:failfast", String.class)).contains("before");
		} finally {
			client.shutdown();
		}
	}
}
