package com.springboard.redis.messaging.stream;

import static org.assertj.core.api.Assertions.assertThat;

import com.springboard.redis.TestRedis;
import com.springboard.redis.cache.RedissonClientBuilder;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Covers {@link RedisStreamConsumer} against a real Redis.
 *
 * <p>Runs against Redis in Docker ({@link TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisStreamConsumerIntegrationTest {

	private static final String STREAM = "springboard-consumer-it";
	private static final String GROUP = "springboard-consumer-it-group";
	private static final int MAX_LEN = 100;
	private static final Duration BLOCK = Duration.ofMillis(50);
	private static final long TIMEOUT_MILLIS = 5000;

	private RedissonClient redissonClient;
	private RedisStreamClient streamClient;

	@BeforeAll
	void connect() {
		redissonClient = RedissonClientBuilder.builder()
				.uri(TestRedis.url())
				.applicationName("redis-stream-consumer-test")
				.build();
		streamClient = new RedisStreamClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		if (redissonClient != null) {
			redissonClient.shutdown();
		}
	}

	@BeforeEach
	void clearStream() {
		redissonClient.getStream(STREAM, StringCodec.INSTANCE).delete();
	}

	/** Entries reach the handler and are acked, so nothing is left pending. */
	@Test
	void deliversEntriesAndAcks() throws InterruptedException {
		CountDownLatch handled = new CountDownLatch(1);
		ConcurrentLinkedQueue<Map<String, String>> received = new ConcurrentLinkedQueue<>();
		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			received.add(fields);
			handled.countDown();
		})) {
			consumer.start();
			streamClient.add(STREAM, Map.of("op", "comment.create"), MAX_LEN);

			assertThat(handled.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
			assertThat(received.peek()).isEqualTo(Map.of("op", "comment.create"));
			assertThat(waitFor(() -> pendingCount() == 0)).as("entry was not acked").isTrue();
		}
	}

	/** Entries added before start are picked up, since the group persists them. */
	@Test
	void deliversEntriesAddedBeforeStart() throws InterruptedException {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		CountDownLatch handled = new CountDownLatch(1);

		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> handled.countDown())) {
			consumer.start();

			assertThat(handled.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
		}
	}

	/** A throwing handler must leave the entry pending so it can be retried, not acked away. */
	@Test
	void failedHandlerLeavesEntryPending() throws InterruptedException {
		CountDownLatch attempted = new CountDownLatch(1);
		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			attempted.countDown();
			throw new IllegalStateException("handler blew up");
		})) {
			consumer.start();
			streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
			assertThat(attempted.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

			// Settle past the point an ack would have landed, then assert it never did — polling for
			// "pending == 1" would pass on the pre-ack read even if the entry were later acked.
			Thread.sleep(500);
			assertThat(pendingCount()).as("failed entry must stay pending for retry").isEqualTo(1);
		}
	}

	/** One failing entry must not stop the loop — later entries still get handled. */
	@Test
	void keepsPollingAfterHandlerFailure() throws InterruptedException {
		CountDownLatch handledOk = new CountDownLatch(1);
		ConcurrentLinkedQueue<Map<String, String>> received = new ConcurrentLinkedQueue<>();
		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			if (fields.containsKey("boom")) {
				throw new IllegalStateException("handler blew up");
			}
			received.add(fields);
			handledOk.countDown();
		})) {
			consumer.start();
			streamClient.add(STREAM, Map.of("boom", "1"), MAX_LEN);
			streamClient.add(STREAM, Map.of("ok", "1"), MAX_LEN);

			assertThat(handledOk.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
			assertThat(received.peek()).isEqualTo(Map.of("ok", "1"));
		}
	}

	/** Two consumers in one group split the work — 20 entries produce 20 handler calls, not 40. */
	@Test
	void twoConsumersEachHandleEntryOnce() throws InterruptedException {
		int total = 20;
		// Counts handler calls rather than counting a latch down: countDown() clamps at zero, so a
		// latch reads the same after 20 calls as after 40 and cannot see the double delivery this
		// test exists to rule out.
		AtomicInteger handled = new AtomicInteger();
		try (RedisStreamConsumer first = newConsumer("consumer-1", fields -> handled.incrementAndGet());
				RedisStreamConsumer second = newConsumer("consumer-2", fields -> handled.incrementAndGet())) {
			first.start();
			second.start();
			for (int i = 0; i < total; i++) {
				streamClient.add(STREAM, Map.of("n", String.valueOf(i)), MAX_LEN);
			}

			assertThat(waitFor(() -> handled.get() >= total)).as("not all entries were handled").isTrue();
			assertThat(waitFor(() -> pendingCount() == 0)).as("all entries should be acked").isTrue();
			// Settle past the point a second copy would have arrived, then assert none did.
			Thread.sleep(500);
			assertThat(handled.get()).as("each entry must be handled exactly once").isEqualTo(total);
		}
	}

	/**
	 * A handler that throws an Error must not end the poll loop. Nothing reads the loop task's
	 * result, so a throwable escaping it would stop the pod consuming with no log line at all.
	 */
	@Test
	void keepsPollingAfterHandlerThrowsAnError() throws InterruptedException {
		CountDownLatch handledOk = new CountDownLatch(1);
		ConcurrentLinkedQueue<Map<String, String>> received = new ConcurrentLinkedQueue<>();
		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			if (fields.containsKey("boom")) {
				throw new StackOverflowError("not a RuntimeException");
			}
			received.add(fields);
			handledOk.countDown();
		})) {
			consumer.start();
			streamClient.add(STREAM, Map.of("boom", "1"), MAX_LEN);
			streamClient.add(STREAM, Map.of("ok", "1"), MAX_LEN);

			assertThat(handledOk.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
					.as("loop died on the Error instead of carrying on").isTrue();
			assertThat(received.peek()).isEqualTo(Map.of("ok", "1"));
		}
	}

	/**
	 * close() must let a running handler finish rather than interrupting it. An interrupt here breaks
	 * a handler mid-write, and an interrupted ack leaves a committed entry pending for redelivery.
	 */
	@Test
	void closeWaitsForAnInFlightHandler() throws InterruptedException {
		CountDownLatch started = new CountDownLatch(1);
		AtomicBoolean finished = new AtomicBoolean();
		AtomicBoolean interrupted = new AtomicBoolean();
		RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			started.countDown();
			try {
				Thread.sleep(1000);
				finished.set(true);
			} catch (InterruptedException e) {
				interrupted.set(true);
				Thread.currentThread().interrupt();
			}
		});
		consumer.start();
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		assertThat(started.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

		consumer.close();

		assertThat(interrupted.get()).as("handler was interrupted instead of drained").isFalse();
		assertThat(finished.get()).as("handler did not get to finish").isTrue();
		assertThat(pendingCount()).as("a drained handler's entry should be acked").isZero();
	}


	/** A second start must not add another pair of loops on the same consumer name. */
	@Test
	void startIsIdempotentWhileRunning() {
		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> { })) {
			assertThat(consumer.start()).as("first start runs the loops").isTrue();
			assertThat(consumer.start()).as("second start must be a no-op").isFalse();
		}
	}

	/** close() is permanent: a closed consumer stays stopped and handles nothing. */
	@Test
	void closedConsumerCannotBeStarted() throws InterruptedException {
		AtomicInteger handled = new AtomicInteger();
		RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> handled.incrementAndGet());
		consumer.start();
		consumer.close();

		assertThat(consumer.start()).as("a closed consumer must not restart").isFalse();
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		Thread.sleep(500);

		assertThat(handled.get()).isZero();
	}

	/** After close the consumer stops handling, and close is safe to call twice. */
	@Test
	void closedConsumerStopsHandling() throws InterruptedException {
		CountDownLatch handled = new CountDownLatch(1);
		ConcurrentLinkedQueue<Map<String, String>> received = new ConcurrentLinkedQueue<>();
		RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			received.add(fields);
			handled.countDown();
		});
		consumer.start();
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		assertThat(handled.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

		consumer.close();
		consumer.close();
		streamClient.add(STREAM, Map.of("n", "2"), MAX_LEN);
		Thread.sleep(500);

		assertThat(received).hasSize(1);
	}

	/**
	 * The dead-pod case: an entry read but never acked must be taken over by another consumer.
	 * Without the reclaim loop it stays pending forever, since readGroup only returns entries never
	 * delivered.
	 */
	@Test
	void reclaimsEntryStrandedByDeadConsumer() throws InterruptedException {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		// Stand in for a pod that read the entry and died: it is pending against "dead-pod", so no
		// readGroup will ever hand it out again.
		streamClient.readGroup(STREAM, GROUP, "dead-pod", 10, BLOCK);
		assertThat(pendingCount()).isEqualTo(1);

		CountDownLatch handled = new CountDownLatch(1);
		try (RedisStreamConsumer survivor = RedisStreamConsumer.builder()
				.streamClient(streamClient)
				.stream(STREAM)
				.group(GROUP)
				.consumer("survivor")
				.blockTimeout(BLOCK)
				.reclaimIdle(Duration.ofMillis(1))
				.reclaimInterval(Duration.ofMillis(100))
				.handler(fields -> handled.countDown())
				.build()) {
			survivor.start();

			assertThat(handled.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
					.as("stranded entry was never reclaimed").isTrue();
			assertThat(waitFor(() -> pendingCount() == 0)).as("reclaimed entry was not acked").isTrue();
		}
	}

	/** An entry still within its idle window belongs to its owner and must not be stolen. */
	@Test
	void doesNotReclaimEntryInsideIdleWindow() throws InterruptedException {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		streamClient.readGroup(STREAM, GROUP, "busy-pod", 10, BLOCK);

		CountDownLatch handled = new CountDownLatch(1);
		try (RedisStreamConsumer other = RedisStreamConsumer.builder()
				.streamClient(streamClient)
				.stream(STREAM)
				.group(GROUP)
				.consumer("other")
				.blockTimeout(BLOCK)
				.reclaimIdle(Duration.ofMinutes(5))
				.reclaimInterval(Duration.ofMillis(100))
				.handler(fields -> handled.countDown())
				.build()) {
			other.start();

			assertThat(handled.await(1, TimeUnit.SECONDS))
					.as("entry inside its idle window must not be reclaimed").isFalse();
			assertThat(pendingCount()).isEqualTo(1);
		}
	}

	/**
	 * Deleting a stream deletes its consumer groups, so every later read fails with NOGROUP. The
	 * consumer has to put the group back by itself — a pod that only creates it at boot loops on the
	 * error until restarted, and comments stop flowing.
	 */
	@Test
	void recoversAfterStreamAndGroupAreDeleted() throws InterruptedException {
		CountDownLatch first = new CountDownLatch(1);
		CountDownLatch afterDelete = new CountDownLatch(1);
		try (RedisStreamConsumer consumer = newConsumer("consumer-1", fields -> {
			if (fields.containsKey("after")) {
				afterDelete.countDown();
				return;
			}
			first.countDown();
		})) {
			consumer.start();
			streamClient.add(STREAM, Map.of("before", "1"), MAX_LEN);
			assertThat(first.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

			// Takes the group with it, so the in-flight read loop starts failing with NOGROUP.
			redissonClient.getStream(STREAM, StringCodec.INSTANCE).delete();
			// Let the loop hit the error at least once before there is anything to read.
			Thread.sleep(200);
			streamClient.add(STREAM, Map.of("after", "1"), MAX_LEN);

			assertThat(afterDelete.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
					.as("consumer never recovered from NOGROUP").isTrue();
		}
	}


	/**
	 * close() during a batch waits for the entry being handled, not the rest of the batch: those stay
	 * pending for reclaim, and no handler is interrupted even when the whole batch would overrun the
	 * drain budget.
	 */
	@Test
	void closeMidBatch_finishesTheCurrentEntry_andLeavesTheRestPending() throws InterruptedException {
		int total = 5;
		streamClient.createGroup(STREAM, GROUP);
		for (int i = 0; i < total; i++) {
			streamClient.add(STREAM, Map.of("n", String.valueOf(i)), MAX_LEN);
		}
		CountDownLatch started = new CountDownLatch(1);
		AtomicBoolean interrupted = new AtomicBoolean();
		AtomicInteger completed = new AtomicInteger();
		RedisStreamConsumer consumer = RedisStreamConsumer.builder()
				.streamClient(streamClient)
				.stream(STREAM)
				.group(GROUP)
				.consumer("mid-batch")
				.batchSize(total)
				.blockTimeout(BLOCK)
				.closeTimeout(Duration.ofMillis(800))
				.handler(fields -> {
					started.countDown();
					try {
						Thread.sleep(600);
						completed.incrementAndGet();
					} catch (InterruptedException e) {
						interrupted.set(true);
						Thread.currentThread().interrupt();
					}
				})
				.build();
		consumer.start();
		assertThat(started.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

		consumer.close(); // the whole batch (3s) would overrun BLOCK + 800ms
		// An overrun returns as soon as close() interrupts; let that interrupt land before asserting.
		Thread.sleep(300);

		assertThat(interrupted.get()).as("a handler was interrupted").isFalse();
		assertThat(completed.get()).isEqualTo(1);
		assertThat(pendingCount()).as("the unhandled rest stays pending").isEqualTo(total - 1);
	}

	/**
	 * When the drain budget runs out, close() interrupts — and nothing may be acked after that. A handler
	 * that catches the interrupt, restores the flag and returns looks exactly like a success, and every
	 * later entry's handler short-circuits on the set flag; acking either would lose the entry. They must
	 * stay pending so another consumer reclaims them.
	 */
	@Test
	void closeOverrunLeavesUnhandledEntriesPending() throws InterruptedException {
		int total = 5;
		streamClient.createGroup(STREAM, GROUP);
		for (int i = 0; i < total; i++) {
			streamClient.add(STREAM, Map.of("n", String.valueOf(i)), MAX_LEN);
		}
		CountDownLatch started = new CountDownLatch(1);
		AtomicBoolean interrupted = new AtomicBoolean();
		AtomicInteger completed = new AtomicInteger();
		RedisStreamConsumer consumer = RedisStreamConsumer.builder()
				.streamClient(streamClient)
				.stream(STREAM)
				.group(GROUP)
				.consumer("slow")
				.batchSize(total)
				.blockTimeout(BLOCK)
				.closeTimeout(Duration.ofMillis(300))
				.handler(fields -> {
					started.countDown();
					try {
						Thread.sleep(2000);
						completed.incrementAndGet();
					} catch (InterruptedException e) {
						// The standard idiom — restore the flag and return — is indistinguishable from success.
						interrupted.set(true);
						Thread.currentThread().interrupt();
					}
				})
				.build();
		consumer.start();
		assertThat(started.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

		consumer.close(); // budget = BLOCK + 300ms, well inside the 2s handler -> falls back to interrupting

		assertThat(waitFor(interrupted::get)).as("test setup: the drain budget must have been exceeded").isTrue();
		// Let the poll thread run past the interrupt before asserting nothing was acked.
		Thread.sleep(500);
		assertThat(completed.get()).isZero();
		assertThat(pendingCount())
				.as("interrupted and never-handled entries must stay pending, not be acked")
				.isEqualTo(total);
	}

	/**
	 * Entries that always fail, at the head of the pending list, must not hide the stranded entries
	 * behind them: each reclaim sweeps the whole list, a page at a time.
	 */
	@Test
	void failingEntriesAtTheHeadOfThePendingList_dontBlockTheRest() {
		streamClient.createGroup(STREAM, GROUP);
		for (int i = 0; i < 30; i++) {
			streamClient.add(STREAM, Map.of("kind", "poison"), 1_000);
		}
		for (int i = 0; i < 20; i++) {
			streamClient.add(STREAM, Map.of("kind", "ok", "n", String.valueOf(i)), 1_000);
		}
		assertThat(streamClient.readGroup(STREAM, GROUP, "dead-pod", 100, BLOCK)).hasSize(50);
		AtomicInteger handledOk = new AtomicInteger();

		try (RedisStreamConsumer consumer = RedisStreamConsumer.builder().streamClient(streamClient).stream(STREAM)
				.group(GROUP).consumer("live-pod").blockTimeout(BLOCK).reclaimIdle(Duration.ofMillis(200))
				.reclaimInterval(Duration.ofMillis(200)).handler(fields -> {
					if ("poison".equals(fields.get("kind"))) {
						throw new IllegalStateException("never succeeds");
					}
					handledOk.incrementAndGet();
				}).build()) {
			consumer.start();

			assertThat(waitFor(() -> handledOk.get() == 20)).as("stranded entries reclaimed: %s", handledOk).isTrue();
			assertThat(waitFor(() -> pendingCount() == 30)).as("only the failing entries stay pending").isTrue();
		}
	}

	/** A group recreated after its stream was deleted starts at the new stream's start, so nothing written meanwhile is skipped. */
	@Test
	void entriesWrittenBeforeTheGroupIsRecreated_areDelivered() throws InterruptedException {
		ConcurrentLinkedQueue<String> received = new ConcurrentLinkedQueue<>();
		try (RedisStreamConsumer consumer = RedisStreamConsumer.builder().streamClient(streamClient).stream(STREAM)
				.group(GROUP).consumer("consumer-1").blockTimeout(BLOCK).errorBackoff(Duration.ofMillis(300))
				.handler(fields -> received.add(fields.get("n"))).build()) {
			consumer.start();
			streamClient.add(STREAM, Map.of("n", "before"), MAX_LEN);
			assertThat(waitFor(() -> received.contains("before"))).isTrue();

			redissonClient.getStream(STREAM, StringCodec.INSTANCE).delete();
			for (int i = 0; i < 5; i++) {
				streamClient.add(STREAM, Map.of("n", "after-" + i), MAX_LEN);
			}

			assertThat(waitFor(() -> received.size() == 6)).as("received %s", received).isTrue();
		}
	}

	private RedisStreamConsumer newConsumer(String name, Consumer<Map<String, String>> handler) {
		return RedisStreamConsumer.builder()
				.streamClient(streamClient)
				.stream(STREAM)
				.group(GROUP)
				.consumer(name)
				.blockTimeout(BLOCK)
				.handler(handler)
				.build();
	}

	/** Polls {@code condition} until it holds or the timeout expires. */
	private boolean waitFor(BooleanSupplier condition) {
		long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return true;
			}
			try {
				Thread.sleep(50);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return condition.getAsBoolean();
	}

	private long pendingCount() {
		return redissonClient.getStream(STREAM, StringCodec.INSTANCE).getPendingInfo(GROUP).getTotal();
	}
}
