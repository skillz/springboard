package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * P4 (part 1) / B5 — {@code WorkerLoop}'s per-fetcher concurrency and its wired-through settings.
 *
 * <p>Whether {@code concurrency} independent blocking pops are genuinely <b>outstanding at once</b>
 * (as opposed to fast-but-serial, which looks identical on a low-latency local Redis) is a structural
 * property of {@code WorkerLoop#start()} — it submits {@code concurrency} independent tasks, each
 * running its own {@code pollLastAndOfferFirstTo} loop. That is verified by reading the method, not
 * by a timing assertion here: with no injected network latency, a black-box timing test cannot tell
 * "K pops in flight" apart from "1 pop, fast enough to look like K," and a wall-clock ratio assertion
 * would be either meaningless or flaky depending on the host's loopback latency (there is no
 * Toxiproxy or similar in this test setup to inject the latency that would make the difference
 * observable). What this class tests instead is exactly the risk a from-one-thread-to-K-threads
 * rewrite introduces: correctness at real concurrency, and that stopping terminates every fetcher.
 */
@Testcontainers(disabledWithoutDocker = true)
class WorkerLoopIntegrationTest {

	private WorkerLoop workerLoop(RedissonClient client, String prefix, int concurrency,
										  Consumer<String> runner) {
		return new WorkerLoop(client, prefix + ":waiting", prefix + ":active", concurrency,
				Duration.ofMillis(300), Duration.ofMillis(50), runner, t -> { });
	}

	/**
	 * Regression: {@code concurrency} independent fetcher threads sharing one permit pool and one
	 * job executor must not lose or duplicate a job. A race introduced by running the same loop body
	 * concurrently (rather than on a single thread, as before) would show up here as a job missing
	 * from {@code processed}, or appearing more than once.
	 */
	@Test
	void processesEveryJobExactlyOnceAtHighConcurrency() throws InterruptedException {
		RedissonClient client = newClient();
		String prefix = "it-workerloop-correctness";
		try {
			int concurrency = 25;
			int total = 500;
			List<String> processed = new CopyOnWriteArrayList<>();
			CountDownLatch done = new CountDownLatch(total);

			WorkerLoop loop = workerLoop(client, prefix, concurrency, id -> {
				processed.add(id);
				done.countDown();
			});
			loop.start();

			for (int i = 0; i < total; i++) {
				client.getBlockingQueue(prefix + ":waiting", StringCodec.INSTANCE).add("job-" + i);
			}

			assertThat(done.await(30, TimeUnit.SECONDS)).as("not all jobs were processed in time").isTrue();
			loop.stop();
			loop.shutdown();

			assertThat(processed.size()).isEqualTo(total);
			assertThat(processed.stream().distinct().count()).as("a job id was processed more than once").isEqualTo(total);
		} finally {
			client.getKeys().deleteByPattern(prefix + ":*");
			client.shutdown();
		}
	}

	/**
	 * {@code stop()} lets each fetcher finish the pop it's in instead of interrupting it: an interrupt
	 * landing while a reply is on its way throws the popped id away and strands the job in
	 * {@code active}. A job a finishing pop returns after {@code stop()} isn't started, since the
	 * queue may already be closing; it goes straight back to {@code waiting}. Once the pops have
	 * timed out no fetcher is left to take later jobs.
	 */
	@Test
	void stop_putsWhatInFlightPopsReturnBackInWaiting_andThenEveryFetcherIsGone() throws InterruptedException {
		RedissonClient client = newClient();
		String prefix = "it-workerloop-stop";
		WorkerLoop loop = null;
		try {
			int concurrency = 5;
			Duration pollTimeout = Duration.ofSeconds(1);
			List<String> processed = new CopyOnWriteArrayList<>();
			loop = new WorkerLoop(client, prefix + ":waiting", prefix + ":active", concurrency,
					pollTimeout, Duration.ofMillis(50), processed::add, t -> { });
			loop.start();
			Thread.sleep(200);

			loop.stop();
			for (int i = 0; i < 3; i++) {
				client.getBlockingQueue(prefix + ":waiting", StringCodec.INSTANCE).add("in-flight-" + i);
			}
			Thread.sleep(pollTimeout.toMillis() + 500);

			assertThat(processed).as("no job starts after stop()").isEmpty();
			assertThat(client.getList(prefix + ":active", StringCodec.INSTANCE).readAll()).as("nothing stranded").isEmpty();
			assertThat(client.getList(prefix + ":waiting", StringCodec.INSTANCE).readAll())
					.containsExactlyInAnyOrder("in-flight-0", "in-flight-1", "in-flight-2");

			client.getBlockingQueue(prefix + ":waiting", StringCodec.INSTANCE).add("late");
			Thread.sleep(500);
			assertThat(processed).as("a fetcher survived stop()").isEmpty();
		} finally {
			if (loop != null) {
				loop.shutdown();
			}
			client.getKeys().deleteByPattern(prefix + ":*");
			client.shutdown();
		}
	}

	/**
	 * A pop that returns after the queue has given up draining and shut the job executor down puts
	 * the id back in {@code waiting} instead of dying with it in {@code active}.
	 */
	@Test
	void aJobRefusedByAShutDownExecutor_goesBackToWaiting() throws InterruptedException {
		RedissonClient client = newClient();
		String prefix = "it-workerloop-refused";
		CountDownLatch inPop = new CountDownLatch(1);
		WorkerLoop loop = new WorkerLoop(client, prefix + ":waiting", prefix + ":active", 1,
				Duration.ofSeconds(2), Duration.ofMillis(50), id -> { }, t -> { });
		try {
			loop.start();
			Thread.sleep(200);
			loop.shutdown();
			client.getBlockingQueue(prefix + ":waiting", StringCodec.INSTANCE).add("refused");

			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (System.nanoTime() < deadline
					&& client.getList(prefix + ":waiting", StringCodec.INSTANCE).size() == 0) {
				Thread.sleep(20);
			}
			Thread.sleep(200);
			assertThat(client.getList(prefix + ":active", StringCodec.INSTANCE).readAll()).isEmpty();
			assertThat(client.getList(prefix + ":waiting", StringCodec.INSTANCE).readAll()).containsExactly("refused");
		} finally {
			loop.stop();
			client.getKeys().deleteByPattern(prefix + ":*");
			client.shutdown();
		}
	}

	/** A fetcher sleeping out a failure backoff (up to 30 s) wakes on {@code stop()} and exits. */
	@Test
	void stop_wakesAFetcherInItsFailureBackoff() throws InterruptedException {
		RedissonClient client = newClient();
		String prefix = "it-workerloop-backoff";
		client.getBucket(prefix + ":waiting", StringCodec.INSTANCE).set("not a list");
		AtomicInteger failures = new AtomicInteger();
		WorkerLoop loop = new WorkerLoop(client, prefix + ":waiting", prefix + ":active", 1,
				Duration.ofMillis(200), Duration.ofSeconds(20), id -> { }, t -> failures.incrementAndGet());
		try {
			loop.start();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (failures.get() == 0 && System.nanoTime() < deadline) {
				Thread.sleep(20);
			}
			assertThat(failures.get()).isEqualTo(1);

			loop.stop();
			loop.shutdown();
			assertThat(loop.awaitTermination(Duration.ofSeconds(2))).as("fetcher still asleep in its 20 s backoff").isTrue();
		} finally {
			client.getKeys().deleteByPattern(prefix + ":*");
			client.shutdown();
		}
	}

	private RedissonClient newClient() {
		Config config = new Config();
		config.useSingleServer().setAddress(QueueTestSupport.address());
		return Redisson.create(config);
	}
}
