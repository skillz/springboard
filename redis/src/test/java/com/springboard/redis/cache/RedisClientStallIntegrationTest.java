package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.PausableRedis;

/**
 * When Redis stalls past the command timeout, the calls a retry would run twice throw instead: the
 * client's retry re-sends a command whose first attempt Redis still runs once it resumes.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisClientStallIntegrationTest {

	private static final Duration STALL = Duration.ofMillis(2_200);

	private PausableRedis redis;
	private RedissonClient redissonClient;
	private RedisClient redisClient;

	@BeforeAll
	void connect() {
		redis = new PausableRedis();
		redissonClient = redis.newClient();
		redisClient = new RedisClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		redissonClient.shutdown();
		redis.stop();
	}

	/** Commands sent during the stall run once Redis resumes; give them a moment, then check nothing ran twice. */
	private void assertCounterSettlesAt(String key, long expected) {
		Awaitility.await().atMost(Duration.ofSeconds(5))
				.untilAsserted(() -> assertThat(redisClient.getCounter(key)).isGreaterThanOrEqualTo(expected));
		Awaitility.await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
				.untilAsserted(() -> assertThat(redisClient.getCounter(key)).isEqualTo(expected));
	}

	@Test
	void getAndDelete_throwsInsteadOfSilentlyLosingTheValue() {
		String key = "Data:stall:token";
		redisClient.setInBucket(key, "one-shot");

		CompletableFuture<Void> stall = redis.pauseFor(STALL);
		assertThatThrownBy(() -> redisClient.getAndDeleteFromBucket(key, String.class)).isInstanceOf(RedisException.class);
		stall.join();
	}

	@Test
	void incrementCounterWithTTL_countsOnce() {
		String key = "Data:stall:window";
		redisClient.deleteBucket(key);

		redisClient.incrementCounterWithTTL(key, Duration.ofMinutes(1));

		CompletableFuture<Void> stall = redis.pauseFor(STALL);
		assertThatThrownBy(() -> redisClient.incrementCounterWithTTL(key, Duration.ofMinutes(1)))
				.isInstanceOf(RedisException.class);
		stall.join();

		assertCounterSettlesAt(key, 2L);
	}

	@Test
	void executeScript_runsOnce() {
		String key = "Data:stall:script";
		redisClient.deleteBucket(key);

		String script = "return redis.call('INCR', KEYS[1])";
		redisClient.executeScript(script, RScript.ReturnType.LONG, List.of(key), Long.class);

		CompletableFuture<Void> stall = redis.pauseFor(STALL);
		assertThatThrownBy(() -> redisClient.executeScript(script, RScript.ReturnType.LONG, List.of(key), Long.class))
				.isInstanceOf(RedisException.class);
		stall.join();

		assertCounterSettlesAt(key, 2L);
	}

	@Test
	void batch_runsOnce() {
		String key = "Data:stall:batch";
		redisClient.deleteBucket(key);

		redisClient.execute(List.of(redisClient.incrementCounterWithTTLAsync(key, Duration.ofMinutes(1))));

		CompletableFuture<Void> stall = redis.pauseFor(STALL);
		assertThatThrownBy(() -> redisClient.execute(List.of(redisClient.incrementCounterWithTTLAsync(key, Duration.ofMinutes(1)))))
				.isInstanceOf(RedisException.class);
		stall.join();

		assertCounterSettlesAt(key, 2L);
	}
}
