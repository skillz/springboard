package com.springboard.redis.messaging.pubsub;

import static org.assertj.core.api.Assertions.assertThat;

import com.springboard.redis.TestRedis;
import com.springboard.redis.cache.RedissonClientBuilder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Covers {@link RedisPubSubClient} against a real Redis.
 *
 * <p>The point is cross-language interop: the other end of these channels is a Node service, so the
 * wire bytes are what matter. Assertions read messages through an independently-resolved
 * {@link StringCodec} topic, since publishing and subscribing through the same client would pass
 * under either codec and prove nothing.
 *
 * <p>Runs against Redis in Docker ({@link TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisPubSubClientIntegrationTest {

	private static final String CHANNEL = "springboard-pubsub-it";

	private RedissonClient redissonClient;
	private RedisPubSubClient pubSubClient;

	@BeforeAll
	void connect() {
		redissonClient = RedissonClientBuilder.builder()
				.uri(TestRedis.url())
				.applicationName("redis-pubsub-test")
				.build();
		pubSubClient = new RedisPubSubClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		if (redissonClient != null) {
			redissonClient.shutdown();
		}
	}

	/** A published object must hit the wire as plain JSON — no envelope, no extra quoting. */
	@Test
	void publishesPlainJsonOnTheWire() throws InterruptedException {
		BlockingQueue<String> received = subscribeRaw(CHANNEL);

		pubSubClient.publish(CHANNEL, new Comment("c-1", "hello"));

		assertThat(received.poll(5, TimeUnit.SECONDS))
				.isEqualTo("{\"id\":\"c-1\",\"body\":\"hello\"}");
	}

	/** A raw JSON string must be relayed byte-for-byte — no parse, no re-serialize, no re-quoting. */
	@Test
	void publishRawRelaysVerbatim() throws InterruptedException {
		BlockingQueue<String> received = subscribeRaw(CHANNEL);
		String json = "{\"kind\":\"comment.created\",\"n\":1.50,\"z\":null}";

		pubSubClient.publishRaw(CHANNEL, json);

		assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(json);
	}

	/** Pub/sub drops a message nobody is listening for — callers needing delivery can't use this. */
	@Test
	void publishWithNoSubscribersReportsZeroReceivers() {
		assertThat(pubSubClient.publish("springboard-pubsub-it-nobody", new Comment("c-2", "void")))
				.isZero();
	}

	/** A round trip through the client's own subscribe must hand back the deserialized object. */
	@Test
	void subscribeDeserializesToType() throws InterruptedException {
		BlockingQueue<Comment> received = new ArrayBlockingQueue<>(8);
		try (RedisPubSubSubscription ignored =
				pubSubClient.subscribe(CHANNEL, Comment.class, received::add)) {
			settle();

			pubSubClient.publish(CHANNEL, new Comment("c-3", "typed"));

			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(new Comment("c-3", "typed"));
		}
	}

	/**
	 * The interop direction that matters most: a plain JSON publish, as a Node publisher emits, must
	 * decode through {@link RedisPubSubClient#subscribe}.
	 */
	@Test
	void subscribeDecodesForeignPlainJsonPublish() throws InterruptedException {
		BlockingQueue<Comment> received = new ArrayBlockingQueue<>(8);
		try (RedisPubSubSubscription ignored =
				pubSubClient.subscribe(CHANNEL, Comment.class, received::add)) {
			settle();

			redissonClient.getTopic(CHANNEL, StringCodec.INSTANCE)
					.publish("{\"id\":\"c-4\",\"body\":\"from node\"}");

			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(new Comment("c-4", "from node"));
		}
	}

	/** An unparseable message must be dropped and delivery must continue. */
	@Test
	void unparseableMessageIsDroppedAndDeliveryContinues() throws InterruptedException {
		BlockingQueue<Comment> received = new ArrayBlockingQueue<>(8);
		try (RedisPubSubSubscription ignored =
				pubSubClient.subscribe(CHANNEL, Comment.class, received::add)) {
			settle();
			RTopic raw = redissonClient.getTopic(CHANNEL, StringCodec.INSTANCE);

			raw.publish("not json at all");
			raw.publish("{\"id\":\"c-5\",\"body\":\"after the bad one\"}");

			assertThat(received.poll(5, TimeUnit.SECONDS))
					.isEqualTo(new Comment("c-5", "after the bad one"));
		}
	}

	/** Likewise for a throwing handler — the next message must still arrive. */
	@Test
	void throwingHandlerDoesNotStopDelivery() throws InterruptedException {
		BlockingQueue<String> received = new ArrayBlockingQueue<>(8);
		try (RedisPubSubSubscription ignored = pubSubClient.subscribeRaw(CHANNEL, json -> {
			if (json.contains("boom")) {
				throw new IllegalStateException("handler blew up");
			}
			received.add(json);
		})) {
			settle();

			pubSubClient.publishRaw(CHANNEL, "{\"boom\":true}");
			pubSubClient.publishRaw(CHANNEL, "{\"ok\":true}");

			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"ok\":true}");
		}
	}

	/** After close() the listener is detached, so a later publish must not reach the handler. */
	@Test
	void closedSubscriptionStopsReceiving() throws InterruptedException {
		BlockingQueue<String> received = new ArrayBlockingQueue<>(8);
		RedisPubSubSubscription subscription = pubSubClient.subscribeRaw(CHANNEL, received::add);
		settle();
		subscription.close();
		subscription.close(); // idempotent

		pubSubClient.publishRaw(CHANNEL, "{\"afterClose\":true}");

		assertThat(received.poll(1, TimeUnit.SECONDS)).isNull();
	}

	/** Registered before subscribe, the hook runs once for the initial subscription. */
	@Test
	void onSubscribedRegisteredBeforeSubscribeRunsAtStartup() throws InterruptedException {
		String channel = CHANNEL + "-hook-first";
		CountDownLatch ran = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();
		try (RedisPubSubSubscription hook = pubSubClient.onSubscribed(channel, () -> { runs.incrementAndGet(); ran.countDown(); });
				RedisPubSubSubscription ignored = pubSubClient.subscribeRaw(channel, json -> { })) {
			assertThat(ran.await(5, TimeUnit.SECONDS)).as("hook must run for the initial subscription").isTrue();
			settle();
			assertThat(runs.get()).as("one subscription, one run").isEqualTo(1);
		}
	}

	/**
	 * Registered after subscribe, the hook misses the initial subscription and only sees later
	 * re-subscribes — the ordering the javadoc warns about. Pinned so that changing it either way is a
	 * deliberate decision with a doc change attached.
	 */
	@Test
	void onSubscribedRegisteredAfterSubscribeMissesStartup() throws InterruptedException {
		String channel = CHANNEL + "-hook-after";
		AtomicInteger runs = new AtomicInteger();
		try (RedisPubSubSubscription ignored = pubSubClient.subscribeRaw(channel, json -> { })) {
			settle();
			try (RedisPubSubSubscription hook = pubSubClient.onSubscribed(channel, runs::incrementAndGet)) {
				settle();
				assertThat(runs.get()).as("no subscribe event fires for an already-subscribed channel").isZero();
			}
		}
	}

	/** Subscribes on a separate {@link StringCodec} topic, so assertions see raw wire bytes. */
	private BlockingQueue<String> subscribeRaw(String channel) throws InterruptedException {
		BlockingQueue<String> received = new ArrayBlockingQueue<>(8);
		RTopic topic = redissonClient.getTopic(channel, StringCodec.INSTANCE);
		topic.addListener(String.class, (c, msg) -> received.add(msg));
		settle();
		return received;
	}

	/** Redisson subscribes asynchronously; without this wait a publish can beat it and be dropped. */
	private void settle() throws InterruptedException {
		Thread.sleep(200);
	}

	private record Comment(String id, String body) {}

	/** Redisson delivers on 16 shared threads; slow handlers on more channels than that must not delay another channel. */
	@Test
	void slowHandlersOnManyChannels_dontDelayAnotherChannel() throws InterruptedException {
		java.util.List<RedisPubSubSubscription> slow = new java.util.ArrayList<>();
		CountDownLatch slowStarted = new CountDownLatch(20);
		for (int i = 0; i < 20; i++) {
			slow.add(pubSubClient.subscribeRaw(CHANNEL + "-slow-" + i, json -> {
				slowStarted.countDown();
				try {
					Thread.sleep(3_000);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}));
		}
		BlockingQueue<String> fast = new ArrayBlockingQueue<>(1);
		RedisPubSubSubscription fastSubscription = pubSubClient.subscribeRaw(CHANNEL + "-fast", fast::offer);
		try {
			for (int i = 0; i < 20; i++) {
				pubSubClient.publishRaw(CHANNEL + "-slow-" + i, "{}");
			}
			assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();

			long sent = System.nanoTime();
			pubSubClient.publishRaw(CHANNEL + "-fast", "{\"n\":1}");

			assertThat(fast.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"n\":1}");
			assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent)).isLessThan(1_000);
		} finally {
			fastSubscription.close();
			slow.forEach(RedisPubSubSubscription::close);
		}
	}
}
