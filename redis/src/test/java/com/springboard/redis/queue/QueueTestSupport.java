package com.springboard.redis.queue;

import com.springboard.redis.TestRedis;
import com.springboard.redis.cache.RedissonClientBuilder;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.redisson.api.RedissonClient;

/**
 * Shared helpers for the job-queue integration tests. Builds a real client via
 * {@link RedissonClientBuilder} against the Redis in Docker ({@link TestRedis}), and provides a tiny
 * poll helper.
 */
final class QueueTestSupport {

	private QueueTestSupport() {
	}

	static String address() {
		return TestRedis.url();
	}

	static RedissonClient client() {
		return RedissonClientBuilder.builder()
				.uri(address())
				.applicationName("job-queue-test")
				.build();
	}

	/** A single client shared across the tests' queues (never explicitly shut down; JVM exit). */
	static RedissonClient sharedClient() {
		return SharedClient.INSTANCE;
	}

	/** Lazy holder: the client is built on first use, once, without locking. */
	private static final class SharedClient {
		private static final RedissonClient INSTANCE = client();
	}

	static QueueSettings.Builder settings() {
		return QueueSettings.builder().redissonClient(sharedClient());
	}

	static QueueSettings.Builder settings(RedissonClient client) {
		return QueueSettings.builder().redissonClient(client);
	}

	/** Poll {@code condition} until true or {@code timeout} elapses; fails the test on timeout. */
	static void awaitUntil(Duration timeout, BooleanSupplier condition) {
		long deadlineNanos = System.nanoTime() + timeout.toNanos();
		while (System.nanoTime() < deadlineNanos) {
			if (condition.getAsBoolean()) {
				return;
			}
			try {
				Thread.sleep(20);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError("interrupted while awaiting condition", e);
			}
		}
		if (!condition.getAsBoolean()) {
			throw new AssertionError("condition not met within " + timeout);
		}
	}
}
