package com.springboard.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.springboard.redis.cache.RedisClient;
import com.springboard.redis.cache.RedissonClientBuilder;
import com.springboard.redis.lock.DistributedLockClient;
import com.springboard.redis.messaging.pubsub.RedisPubSubClient;
import com.springboard.redis.messaging.pubsub.RedisPubSubSubscription;
import com.springboard.redis.messaging.stream.RedisStreamClient;
import com.springboard.redis.queue.Queue;
import com.springboard.redis.queue.QueueFactory;
import com.springboard.redis.queue.SpringboardQueueAutoConfiguration;

/**
 * A service with two Redis endpoints: cache and locks on the main one, messaging and the job queue
 * on a second one shared through one bean with two area names. Each write is looked for on both
 * servers, so an area on the wrong endpoint shows up as a key in the wrong place.
 */
@Testcontainers(disabledWithoutDocker = true)
class MultipleEndpointsIntegrationTest {

	@Container
	private static final GenericContainer<?> EVENTS_REDIS =
			new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

	@Configuration
	static class TwoEndpoints {

		@Bean(destroyMethod = "shutdown")
		RedissonClient redissonClient() {
			return TestRedis.newClient("multi-endpoint-main");
		}

		@Bean(name = { "messagingRedissonClient", "queueRedissonClient" }, destroyMethod = "shutdown")
		RedissonClient eventsRedissonClient() {
			return RedissonClientBuilder.builder()
					.uri("redis://" + EVENTS_REDIS.getHost() + ":" + EVENTS_REDIS.getMappedPort(6379))
					.applicationName("multi-endpoint-events")
					.build();
		}
	}

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
					SpringboardRedisAutoConfiguration.class, SpringboardQueueAutoConfiguration.class))
			.withUserConfiguration(TwoEndpoints.class);

	private boolean exists(RedissonClient server, String key) {
		return server.getKeys().countExists(key) == 1;
	}

	@Test
	void eachAreaWritesToItsOwnEndpoint() {
		runner.run(context -> {
			RedissonClient main = context.getBean("redissonClient", RedissonClient.class);
			RedissonClient events = context.getBean("messagingRedissonClient", RedissonClient.class);

			context.getBean(RedisClient.class).setInBucket("Data:multi-endpoint:cached", "v");
			assertThat(exists(main, "Data:multi-endpoint:cached")).as("cache on main").isTrue();
			assertThat(exists(events, "Data:multi-endpoint:cached")).as("cache not on events").isFalse();

			DistributedLockClient locks = context.getBean(DistributedLockClient.class);
			locks.runWithLock("Lock:multi-endpoint", 1, TimeUnit.SECONDS, () -> {
				assertThat(main.getLock("Lock:multi-endpoint").isLocked()).as("lock on main").isTrue();
				assertThat(events.getLock("Lock:multi-endpoint").isLocked()).as("lock not on events").isFalse();
			});

			context.getBean(RedisStreamClient.class).add("multi-endpoint-stream", Map.of("k", "v"), 100);
			assertThat(exists(events, "multi-endpoint-stream")).as("stream on events").isTrue();
			assertThat(exists(main, "multi-endpoint-stream")).as("stream not on main").isFalse();

			Queue<String> queue = context.getBean(QueueFactory.class).queue("multi-endpoint", String.class);
			AtomicInteger handled = new AtomicInteger();
			queue.process(job -> handled.incrementAndGet());
			queue.createJob("payload").save();
			Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
				assertThat(handled).hasValue(1);
				assertThat(queue.checkHealth().active()).isZero();
			});
			assertThat(main.getKeys().getKeysStreamByPattern("Queue:multi-endpoint:*").count()).as("queue not on main").isZero();
			assertThat(events.getKeys().getKeysStreamByPattern("Queue:multi-endpoint:*").count()).as("queue on events").isPositive();
		});
	}

	@Test
	void pubSub_listensOnTheMessagingEndpointOnly() {
		runner.run(context -> {
			RedissonClient main = context.getBean("redissonClient", RedissonClient.class);
			RedissonClient events = context.getBean("messagingRedissonClient", RedissonClient.class);
			CopyOnWriteArrayList<String> received = new CopyOnWriteArrayList<>();

			try (RedisPubSubSubscription subscription =
					context.getBean(RedisPubSubClient.class).subscribeRaw("multi-endpoint-channel", received::add)) {
				Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
						events.getTopic("multi-endpoint-channel", StringCodec.INSTANCE).countSubscribers() == 1);
				main.getTopic("multi-endpoint-channel", StringCodec.INSTANCE).publish("{\"via\":\"main\"}");
				events.getTopic("multi-endpoint-channel", StringCodec.INSTANCE).publish("{\"via\":\"events\"}");

				Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !received.isEmpty());
				Thread.sleep(200);
				assertThat(received).containsExactly("{\"via\":\"events\"}");
			}
		});
	}

	@Test
	void withOneClient_everythingSharesIt() {
		new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(
						SpringboardRedisAutoConfiguration.class, SpringboardQueueAutoConfiguration.class))
				.withBean("redissonClient", RedissonClient.class, () -> TestRedis.newClient("multi-endpoint-single"))
				.run(context -> {
					RedissonClient only = context.getBean(RedissonClient.class);
					context.getBean(RedisStreamClient.class).add("single-endpoint-stream", Map.of("k", "v"), 100);
					context.getBean(RedisClient.class).setInBucket("Data:single-endpoint", "v");
					assertThat(exists(only, "single-endpoint-stream")).isTrue();
					assertThat(exists(only, "Data:single-endpoint")).isTrue();
					assertThat(context).hasSingleBean(QueueFactory.class);
					assertPubSubRunsOn(only, context.getBean(RedisPubSubClient.class), "single-endpoint-channel");
					only.shutdown();
				});
	}

	@Configuration
	static class CacheAndQueueOnly {

		@Bean(destroyMethod = "shutdown")
		RedissonClient redissonClient() {
			return TestRedis.newClient("multi-endpoint-cache");
		}

		@Bean(destroyMethod = "shutdown")
		RedissonClient queueRedissonClient() {
			return RedissonClientBuilder.builder()
					.uri("redis://" + EVENTS_REDIS.getHost() + ":" + EVENTS_REDIS.getMappedPort(6379))
					.applicationName("multi-endpoint-queue")
					.build();
		}
	}

	@Test
	void withoutAMessagingClient_messagingFallsBackToTheCacheClient() {
		new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(
						SpringboardRedisAutoConfiguration.class, SpringboardQueueAutoConfiguration.class))
				.withUserConfiguration(CacheAndQueueOnly.class)
				.run(context -> {
					RedissonClient cache = context.getBean("redissonClient", RedissonClient.class);
					RedissonClient queue = context.getBean("queueRedissonClient", RedissonClient.class);

					context.getBean(RedisStreamClient.class).add("fallback-stream", Map.of("k", "v"), 100);
					assertThat(exists(cache, "fallback-stream")).as("stream on the cache Redis").isTrue();
					assertThat(exists(queue, "fallback-stream")).as("stream not on the queue Redis").isFalse();

					assertPubSubRunsOn(cache, context.getBean(RedisPubSubClient.class), "fallback-channel");
					assertThat(queue.getTopic("fallback-channel", StringCodec.INSTANCE).countSubscribers()).isZero();
				});
	}

	private void assertPubSubRunsOn(RedissonClient server, RedisPubSubClient pubSub, String channel) throws Exception {
		CopyOnWriteArrayList<String> received = new CopyOnWriteArrayList<>();
		try (RedisPubSubSubscription subscription = pubSub.subscribeRaw(channel, received::add)) {
			Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
					server.getTopic(channel, StringCodec.INSTANCE).countSubscribers() == 1);
			server.getTopic(channel, StringCodec.INSTANCE).publish("{\"via\":\"server\"}");
			Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !received.isEmpty());
			assertThat(received).containsExactly("{\"via\":\"server\"}");
		}
	}
}
