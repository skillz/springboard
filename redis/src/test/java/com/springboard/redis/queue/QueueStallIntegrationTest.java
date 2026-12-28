package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.PausableRedis;

/**
 * When Redis stalls past the command timeout, saving a job throws instead of enqueueing it twice: a
 * retry re-sends the addJob script, and Redis runs the first attempt too once it resumes.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QueueStallIntegrationTest {

	private static final Duration STALL = Duration.ofMillis(2_200);

	private PausableRedis redis;
	private RedissonClient redissonClient;

	@BeforeAll
	void connect() {
		redis = new PausableRedis();
		redissonClient = redis.newClient();
	}

	@AfterAll
	void disconnect() {
		redissonClient.shutdown();
		redis.stop();
	}

	private Queue<String> producer(String name) {
		return Queue.create(name, String.class, QueueTestSupport.settings(redissonClient).isWorker(false).build());
	}

	/** Commands sent during the stall run once Redis resumes; wait for them, then check nothing ran twice. */
	private void assertWaitingSettlesAt(Queue<String> queue, long expected) {
		Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> queue.checkHealth().waiting() >= expected);
		Awaitility.await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
				.untilAsserted(() -> assertThat(queue.checkHealth().waiting()).isEqualTo(expected));
	}

	@Test
	void save_enqueuesOnce() {
		String name = "it-stall-save";
		Queue<String> queue = producer(name);
		try {
			queue.createJob("warm-up").save();

			CompletableFuture<Void> stall = redis.pauseFor(STALL);
			assertThatThrownBy(() -> queue.createJob("once").save()).isInstanceOf(RedisException.class);
			stall.join();

			assertWaitingSettlesAt(queue, 2);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void saveAll_enqueuesEachJobOnce() {
		String name = "it-stall-save-all";
		Queue<String> queue = producer(name);
		try {
			queue.createJob("warm-up").save();
			List<Job<String>> batch = List.of(queue.createJob("a"), queue.createJob("b"), queue.createJob("c"));

			CompletableFuture<Void> stall = redis.pauseFor(STALL);
			try {
				Map<Job<String>, Throwable> errors = queue.saveAll(batch);
				assertThat(errors).as("saveAll reported the stall").isNotEmpty();
			} catch (RedisException expected) {
				// The whole pipeline failing is reported this way instead.
			}
			stall.join();

			assertWaitingSettlesAt(queue, 4);
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
