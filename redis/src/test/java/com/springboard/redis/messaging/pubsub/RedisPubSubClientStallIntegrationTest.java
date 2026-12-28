package com.springboard.redis.messaging.pubsub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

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
 * When Redis stalls past the command timeout, publishing throws instead of delivering twice: a retry
 * re-sends the PUBLISH, and Redis delivers the first attempt too once it resumes.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisPubSubClientStallIntegrationTest {

	private static final Duration STALL = Duration.ofMillis(2_200);

	private PausableRedis redis;
	private RedissonClient publisherClient;
	private RedissonClient subscriberClient;

	@BeforeAll
	void connect() {
		redis = new PausableRedis();
		publisherClient = redis.newClient();
		subscriberClient = redis.newClient();
	}

	@AfterAll
	void disconnect() {
		publisherClient.shutdown();
		subscriberClient.shutdown();
		redis.stop();
	}

	@Test
	void publish_deliversOnce() {
		String channel = "Chan:stall:publish";
		List<String> received = new CopyOnWriteArrayList<>();
		RedisPubSubClient publisher = new RedisPubSubClient(publisherClient);
		try (RedisPubSubSubscription subscription =
				new RedisPubSubClient(subscriberClient).subscribe(channel, String.class, received::add)) {
			publisher.publish(channel, "warm-up");
			Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 1);

			CompletableFuture<Void> stall = redis.pauseFor(STALL);
			assertThatThrownBy(() -> publisher.publish(channel, "once")).isInstanceOf(RedisException.class);
			stall.join();

			Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> received.size() >= 2);
			Awaitility.await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
					.untilAsserted(() -> assertThat(received).containsExactly("warm-up", "once"));
		}
	}
}
