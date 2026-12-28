package com.springboard.redis;

import org.redisson.api.RedissonClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.springboard.redis.cache.RedissonClientBuilder;

/**
 * One Redis in Docker shared by every integration test in the module, started on first use. Test
 * classes that use it carry {@code @Testcontainers(disabledWithoutDocker = true)}, so they are
 * skipped where Docker is absent. Tests keep to their own keys.
 */
public final class TestRedis {

	private static final GenericContainer<?> REDIS =
			new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

	static {
		REDIS.start();
	}

	private TestRedis() {
	}

	public static String url() {
		return "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
	}

	public static RedissonClient newClient(String applicationName) {
		return RedissonClientBuilder.builder().uri(url()).applicationName(applicationName).build();
	}
}
