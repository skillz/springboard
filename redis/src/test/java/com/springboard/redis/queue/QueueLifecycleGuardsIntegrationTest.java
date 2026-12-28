package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * B1, B3, B7, B9, B10 — API-hygiene fixes. Each is small and independent of the correctness/scale
 * work; grouped here because none needed the migration this repo has deferred (C1+P2+P10).
 */
@Testcontainers(disabledWithoutDocker = true)
class QueueLifecycleGuardsIntegrationTest {

	// --- B1: operations after close() are rejected, not silently accepted or confusingly thrown ---

	/**
	 * The dangerous case: an injected client stays alive after {@code close()}, so without the
	 * guard a post-close write would silently succeed against a queue nobody is draining.
	 */
	@Test
	void operationsAfterCloseAreRejectedEvenOnAnInjectedClient() {
		Config config = new Config();
		config.useSingleServer().setAddress(QueueTestSupport.address());
		RedissonClient shared = Redisson.create(config);
		try {
			Queue<String> queue = Queue.create("it-guard-injected", String.class,
					QueueSettings.builder().redissonClient(shared).isWorker(false).build());
			queue.destroy();
			queue.close();

			assertThatThrownBy(() -> queue.createJob("x").save()).isInstanceOf(QueueClosedException.class);
			assertThatThrownBy(() -> queue.getJob("1")).isInstanceOf(QueueClosedException.class);
			assertThatThrownBy(() -> queue.checkHealth()).isInstanceOf(QueueClosedException.class);
			assertThatThrownBy(queue::destroy).isInstanceOf(QueueClosedException.class);
		} finally {
			shared.shutdown();
		}
	}

	/** Every produce/read/mutate entry point is guarded, not just save. */
	@Test
	void everyPublicOperationIsGuardedAfterClose() {
		Queue<String> queue = Queue.create("it-guard-surface", String.class,
				QueueTestSupport.settings().isWorker(false).build());
		Job<String> job = queue.createJob("x").save();
		String id = job.getId();
		queue.destroy(); // clean up Redis state before close, so this test leaves nothing behind
		queue.close();

		assertThatThrownBy(() -> queue.createJob("y").save()).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.getJob(id)).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.getJobs(JobState.WAITING, 0, 10)).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.getJobsFromSet(JobState.SUCCEEDED, 10)).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.isInSet("waiting", id)).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.removeJob(id)).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.retryJob(id)).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(() -> queue.saveAll(List.of(queue.createJob("z")))).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(queue::checkHealth).isInstanceOf(QueueClosedException.class);
		assertThatThrownBy(queue::checkStalledJobs).isInstanceOf(QueueClosedException.class);
		// destroy() again, now that the queue is fully closed: still guarded, regardless of there
		// being nothing left to delete — the check must fire before touching Redis at all.
		assertThatThrownBy(queue::destroy).isInstanceOf(QueueClosedException.class);
	}

	// --- B3: onReady fires, connect() is idempotent, autoConnect=false defers connection ---

	/**
	 * Uses {@code autoConnect(false)} so the listener can be attached before the queue connects —
	 * otherwise the {@code onReady} fired during construction would already be missed, and there
	 * would be nothing left to observe.
	 */
	@Test
	void onReadyFiresOnceConnected() {
		Queue<String> queue = Queue.create("it-onready", String.class,
				QueueTestSupport.settings().isWorker(false).autoConnect(false).build());
		try {
			CountDownLatch ready = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onReady() {
					ready.countDown();
				}
			});

			assertThat(queue.isReady()).as("should not be ready before connect()").isFalse();
			queue.connect();

			awaitUntil(Duration.ofSeconds(5), () -> ready.getCount() == 0);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void connectIsIdempotentAndDoesNotDoubleSubscribe() {
		Queue<String> queue = Queue.create("it-connect-idempotent", String.class,
				QueueTestSupport.settings().isWorker(false).build());
		try {
			long before = queue.client().getTopic(queue.keys().events(), StringCodec.INSTANCE)
					.countListeners();

			queue.connect();
			queue.connect();
			queue.connect();

			long after = queue.client().getTopic(queue.keys().events(), StringCodec.INSTANCE)
					.countListeners();

			assertThat(after).as("repeated connect() calls must not add extra subscriptions").isEqualTo(before);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** With autoConnect off, the queue is inert until connect()/awaitReady() is called. */
	@Test
	void autoConnectFalseDefersConnectionUntilAwaitReady() {
		Queue<String> queue = Queue.create("it-autoconnect-false", String.class,
				QueueTestSupport.settings().isWorker(false).autoConnect(false).build());
		try {
			assertThat(queue.isReady()).as("should not be ready before connect()/awaitReady()").isFalse();

			queue.awaitReady();

			assertThat(queue.isReady()).isTrue();
			// And the queue is now genuinely usable.
			Job<String> job = queue.createJob("late-connect").save();
			assertThat(job.getId() != null).isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	// --- B7: batch save recovers from a mid-batch NOSCRIPT, and still schedules delayed jobs' timer ---

	/**
	 * Simulates the server forgetting a script (a restart, or an operator running SCRIPT FLUSH)
	 * between {@code ensureLoaded()} and a later {@code saveAll}. Without the fix, every job in the
	 * batch would fail with a raw NOSCRIPT error.
	 */
	@Test
	void saveAllRecoversFromNoScriptMidBatch() {
		Queue<String> queue = Queue.create("it-noscript-recovery", String.class,
				QueueTestSupport.settings().isWorker(false).build());
		try {
			queue.client().getScript(StringCodec.INSTANCE).scriptFlush();

			List<Job<String>> batch = List.of(
					queue.createJob("a"), queue.createJob("b"), queue.createJob("c"));

			var errors = queue.saveAll(batch);

			assertThat(errors.isEmpty()).isTrue();
			for (Job<String> job : batch) {
				assertThat(job.getId() != null).as("job should still have received an id").isTrue();
			}
			assertThat(queue.checkHealth().waiting()).isEqualTo(3);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * Regression coverage for saveAll's delayed-job path after the afterJobSaved refactor. Does not
	 * prove the local-timer latency optimization specifically (that's a redundant fast path on top
	 * of the earlierDelayed pub/sub round trip, which already carries this correctly and is not
	 * independently observable from outside) — only that delayed jobs saved via saveAll still run.
	 */
	@Test
	void saveAllDelayedJobsStillActivateAndRun() {
		Queue<String> queue = Queue.create("it-saveall-delayed-run", String.class,
				QueueTestSupport.settings().activateDelayedJobs(true).build());
		try {
			List<String> succeeded = new CopyOnWriteArrayList<>();
			queue.addListener(new QueueListener<String>() {
				@Override
				public void onSucceeded(Job<String> job, Object result) {
					succeeded.add(job.getId());
				}
			});
			queue.process(job -> "ok");

			List<Job<String>> batch = List.of(
					queue.createJob("d1").delayFor(Duration.ofMillis(200)),
					queue.createJob("d2").delayFor(Duration.ofMillis(200)));
			queue.saveAll(batch);

			awaitUntil(Duration.ofSeconds(15), () -> succeeded.size() == 2);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	// --- B9: nextTerm parsing survives a non-integral ZSET score ---

	/**
	 * Scores we write are always integer millisecond timestamps, but the parser must not crash (or
	 * silently mis-schedule for 20 minutes) if a score in `delayed` carries a fractional part.
	 *
	 * <p>Calls {@code raiseDelayedJobs()} directly (package-private for exactly this) rather than
	 * going through the timer/pub-sub machinery — that would make this either flaky (racing a
	 * 20-minute mis-arm) or trivial (needing {@code nearTermWindow} cranked down to make the wait
	 * bearable, which tests the timer, not the parser).
	 */
	@Test
	void fractionalDelayedScoreParsesCleanlyWithoutError() {
		Queue<String> queue = Queue.create("it-fractional-score", String.class,
				QueueTestSupport.settings().isWorker(false).build());
		try {
			List<Throwable> errors = new CopyOnWriteArrayList<>();
			queue.addListener(new QueueListener<String>() {
				@Override
				public void onError(Throwable error) {
					errors.add(error);
				}
			});

			long now = System.currentTimeMillis();
			// Due now: Lua's zrangebyscore comparison is unaffected by a fractional score, so this
			// one raises regardless of the Java-side parsing.
			queue.client().getScoredSortedSet(queue.keys().delayed(), StringCodec.INSTANCE)
					.add(now - 1000 + 0.5, "frac-now");
			// Due soon: its score becomes the script's `nextTerm` return value — the one a
			// Long.parseLong-only parser would silently mis-parse.
			long soonScore = now + 300_000;
			queue.client().getScoredSortedSet(queue.keys().delayed(), StringCodec.INSTANCE)
					.add(soonScore + 0.25, "frac-soon");

			RaiseOutcome outcome = queue.raiseDelayedJobs();

			assertThat(outcome.raised()).as("the due job should raise regardless of score format").isEqualTo(1);
			assertThat(queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE)
					.contains("frac-now")).isTrue();
			assertThat(outcome.nextTermMillis() > 0).as("nextTerm should be the parsed fractional score, not the -1 fallback").isTrue();
			assertThat(outcome.nextTermMillis()).as("the fractional score should round-trip to its integer millisecond value").isEqualTo(soonScore);
			assertThat(errors.isEmpty()).isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	// --- B10: a drain timeout during close() is reported, not silently discarded ---

	@Test
	void closeReportsWhenTheDrainTimesOut() throws InterruptedException {
		String name = "it-drain-timeout";
		Queue<String> queue = Queue.create(name, String.class, QueueTestSupport.settings().build());
		List<Throwable> errors = new CopyOnWriteArrayList<>();
		CountDownLatch handlerStarted = new CountDownLatch(1);
		queue.addListener(new QueueListener<>() {
			@Override
			public void onError(Throwable error) {
				errors.add(error);
			}
		});

		queue.process(job -> {
			handlerStarted.countDown();
			Thread.sleep(2000);
			return null;
		});
		queue.createJob("slow-drain").save();

		try {
			assertThat(handlerStarted.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
			queue.close(Duration.ofMillis(100)); // far shorter than the 2s handler

			awaitUntil(Duration.ofSeconds(5), () ->
					errors.stream().anyMatch(e -> e.getMessage() != null
							&& e.getMessage().contains("did not finish draining")));
		} finally {
			// `queue` is already closed (guarded against further use); clean up its Redis state
			// through a fresh instance rather than reopening it.
			Queue<String> cleanup = Queue.create(name, String.class,
					QueueTestSupport.settings().isWorker(false).build());
			cleanup.destroy();
			cleanup.close();
		}
	}
}
