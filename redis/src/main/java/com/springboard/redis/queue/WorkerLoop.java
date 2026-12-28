package com.springboard.redis.queue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

/**
 * Fetches jobs and runs them with bounded concurrency. {@code concurrency} fetcher threads each run
 * their own blocking {@code BRPOPLPUSH} ({@code waiting} -> {@code active}) loop independently, so up
 * to {@code concurrency} pops can be outstanding at once — matching bee-queue's own model of keeping
 * {@code concurrency - running} pops in flight ({@code queue.js:711-714}), rather than a single
 * fetcher whose throughput ceiling was one job per Redis round trip regardless of {@code concurrency}.
 * Each acquired job then runs on its own virtual thread. A {@link Semaphore} shared across every
 * fetcher bounds in-flight work to {@code concurrency} — acquired <em>before</em> each pop so the
 * fetchers collectively never hold more jobs than the pool can run.
 *
 * <p>Each pop and each wait for a permit uses a finite timeout ({@code pollTimeout}) so every
 * fetcher periodically observes shutdown; draining then just waits to re-acquire every permit.
 * {@link #stop()} never interrupts a fetcher: an interrupt landing while a {@code BRPOPLPUSH} reply
 * is on its way makes Redisson throw away the id it carries, and that job then sits in {@code active}
 * with nobody running it until another worker's stall check reclaims it. The pop finishes instead (at
 * most {@code pollTimeout}), and an id it returns after {@code stop()}, or one the job executor
 * refuses because the queue is closing, goes straight back to {@code waiting} for another worker.
 *
 * <p>A job keeps its permit for as long as its runner is running, including a handler that has
 * timed out but ignores the interrupt, so {@code concurrency} bounds handlers actually running.
 *
 * <p><b>Operational note:</b> a blocking pop holds a Redis connection for its whole timeout, so
 * raising {@code concurrency} raises how many connections may be blocked at once. Size the
 * {@link RedissonClient}'s connection pool accordingly — a pool smaller than {@code concurrency}
 * makes fetchers queue for a connection, silently capping effective concurrency below what was
 * configured.
 */
final class WorkerLoop {

	/** Distinct from any legal delay, so a zero delay cannot masquerade as "no failure yet". */
	private static final long NO_PREVIOUS_FAILURE = -1L;
	private static final long MAX_FAILURE_DELAY_MILLIS = 30_000L;

	private static final String REQUEUE = """
			if redis.call('LREM', KEYS[1], 1, ARGV[1]) > 0 then
			  redis.call('RPUSH', KEYS[2], ARGV[1])
			  return 1
			end
			return 0
			""";

	private final RBlockingQueue<String> waiting;
	private final RScript script;
	private final String activeKey;
	private final int concurrency;
	private final long pollTimeoutMillis;
	private final long initialFailureDelayMillis;
	private final Consumer<String> runner;
	private final Consumer<Throwable> errorSink;

	private final Semaphore permits;
	private final ExecutorService jobExecutor;
	private final ExecutorService fetcherExecutor;
	/** Counted down by {@link #stop()}: wakes fetchers sleeping out a failure backoff. */
	private final CountDownLatch stopped = new CountDownLatch(1);
	private volatile boolean running;

	public WorkerLoop(RedissonClient client, String waitingKey, String activeKey, int concurrency,
					  Duration pollTimeout, Duration initialFailureDelay, Consumer<String> runner,
					  Consumer<Throwable> errorSink) {
		this.waiting = client.getBlockingQueue(waitingKey, StringCodec.INSTANCE);
		this.script = client.getScript(StringCodec.INSTANCE);
		this.activeKey = activeKey;
		this.concurrency = concurrency;
		this.pollTimeoutMillis = pollTimeout.toMillis();
		this.initialFailureDelayMillis = initialFailureDelay.toMillis();
		this.runner = runner;
		this.errorSink = errorSink;
		this.permits = new Semaphore(concurrency);
		this.jobExecutor = Executors.newVirtualThreadPerTaskExecutor();
		this.fetcherExecutor = Executors.newVirtualThreadPerTaskExecutor();
	}

	public void start() {
		running = true;
		for (int i = 0; i < concurrency; i++) {
			fetcherExecutor.submit(this::loop);
		}
	}

	private void loop() {
		// Each fetcher tracks its own consecutive-failure backoff, independently of the others, so
		// one fetcher hitting a Redis blip doesn't throttle fetchers that are working fine.
		long failureDelayMillis = NO_PREVIOUS_FAILURE;
		while (running) {
			try {
				if (!permits.tryAcquire(pollTimeoutMillis, TimeUnit.MILLISECONDS)) {
					continue;
				}
			} catch (InterruptedException e) {
				break;
			}
			if (!running) {
				permits.release();
				break;
			}
			String jobId;
			try {
				jobId = waiting.pollLastAndOfferFirstTo(activeKey, pollTimeoutMillis, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				permits.release();
				break;
			} catch (RuntimeException e) {
				permits.release();
				errorSink.accept(e);
				failureDelayMillis = sleepBackoff(failureDelayMillis);
				continue;
			}
			if (jobId == null) {
				// Timeout tick: nothing waiting. Re-check `running` and try again.
				permits.release();
				failureDelayMillis = NO_PREVIOUS_FAILURE;
				continue;
			}
			failureDelayMillis = NO_PREVIOUS_FAILURE;
			if (!running) {
				// Popped after stop(): the queue may already have given up draining and be closing,
				// so starting the job now could leave it in `active` with nobody to finish it.
				requeue(jobId);
				permits.release();
				break;
			}
			if (!dispatch(jobId)) {
				break;
			}
		}
	}

	/** Hands the job to its own thread; {@code false} if the executor is shut down and the id went back to waiting. */
	private boolean dispatch(String id) {
		try {
			jobExecutor.submit(() -> {
				try {
					runner.accept(id);
				} catch (Throwable t) {
					errorSink.accept(t);
				} finally {
					permits.release();
				}
			});
			return true;
		} catch (RejectedExecutionException closing) {
			requeue(id);
			permits.release();
			return false;
		}
	}

	/**
	 * Puts an id this fetcher took but won't run back where the pop took it from, the tail of
	 * {@code waiting}, so another worker takes it next instead of it waiting in {@code active} for a
	 * stall check. One script, so the id is never in neither list. If even that fails, the id stays in
	 * {@code active} and the stall check recovers it.
	 */
	private void requeue(String id) {
		try {
			script.eval(RScript.Mode.READ_WRITE, REQUEUE, RScript.ReturnType.LONG,
					List.of(activeKey, waiting.getName()), id);
		} catch (RuntimeException e) {
			errorSink.accept(e);
		}
	}

	/** Returns the delay actually slept, so the caller can double it next time. Cut short by {@link #stop()}. */
	private long sleepBackoff(long previousDelayMillis) {
		long delay = nextBackoffMillis(previousDelayMillis);
		try {
			stopped.await(delay, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return delay;
	}

	/**
	 * The next delay in the exponential sequence, given the last one actually slept.
	 *
	 * <p>Package-private and pure so the sequence can be asserted without a Redis or a real sleep --
	 * as {@code sleepBackoff}, it was untestable, which is how the bug below survived.
	 *
	 * <p>{@link #NO_PREVIOUS_FAILURE} is a distinct sentinel rather than {@code 0} on purpose. The
	 * old code used {@code previousDelayMillis == 0} to mean "no failure yet", which is the same
	 * value a zero {@code initialFailureDelay} produces -- so a zero delay read as "first failure"
	 * on every iteration and the sequence never grew: a 0ms spin against an already-failing Redis,
	 * forever. The floor of 1 is belt-and-braces for the same input, since this constructor is
	 * called directly (by tests, and by anyone not going through {@link QueueSettings}) and so does
	 * not get that class's validation.
	 */
	long nextBackoffMillis(long previousDelayMillis) {
		long delay = previousDelayMillis == NO_PREVIOUS_FAILURE
				? initialFailureDelayMillis
				: previousDelayMillis * 2;
		return Math.clamp(delay, 1, MAX_FAILURE_DELAY_MILLIS);
	}

	/** Wait until all in-flight jobs finish (all permits re-acquired) or the timeout elapses. */
	public boolean awaitDrain(Duration timeout) {
		try {
			boolean acquired = permits.tryAcquire(concurrency, timeout.toMillis(), TimeUnit.MILLISECONDS);
			if (acquired) {
				permits.release(concurrency);
			}
			return acquired;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	/** Stops fetching. Fetchers finish the pop or permit wait they're in (at most {@code pollTimeout}) and exit. */
	public void stop() {
		running = false;
		stopped.countDown();
	}

	public void shutdown() {
		jobExecutor.shutdown();
		fetcherExecutor.shutdown();
	}

	/** After {@link #shutdown()}: whether every fetcher and job thread has exited within {@code timeout}. */
	boolean awaitTermination(Duration timeout) throws InterruptedException {
		long deadline = System.nanoTime() + timeout.toNanos();
		return fetcherExecutor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)
				&& jobExecutor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
	}
}
