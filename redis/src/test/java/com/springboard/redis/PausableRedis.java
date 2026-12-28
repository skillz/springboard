package com.springboard.redis;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import org.redisson.api.RedissonClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.springboard.redis.cache.RedissonClientBuilder;

/**
 * A Redis in Docker of its own, for tests that stall it: {@link #pauseFor} freezes the container, so
 * commands sent meanwhile time out on the client and run once it resumes, as they do when a real
 * Redis stalls. Kept apart from {@link TestRedis} so a pause never stalls another test.
 */
public final class PausableRedis {

	private final GenericContainer<?> redis =
			new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

	public PausableRedis() {
		redis.start();
	}

	public RedissonClient newClient() {
		return RedissonClientBuilder.builder().uri("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379)).build();
	}

	/** Freezes Redis now and resumes it after {@code stall}; the future completes on resume. */
	public CompletableFuture<Void> pauseFor(Duration stall) {
		redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
		return CompletableFuture.runAsync(() -> {
			try {
				Thread.sleep(stall);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
			}
		});
	}

	public void stop() {
		redis.stop();
	}
}
