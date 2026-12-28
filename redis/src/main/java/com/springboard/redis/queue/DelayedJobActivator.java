package com.springboard.redis.queue;

import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Owns the {@link EagerTimer} that drives delayed-job activation. When the timer fires it runs the
 * {@code raiseDelayedJobs} script (moving due jobs to {@code waiting}) and re-arms from the returned
 * next near-term time. {@link #schedule(long)} lets producers and the {@code earlierDelayed} pub/sub
 * bring the next activation forward.
 *
 * <p>The raise is bounded per run. When the cap is hit and jobs are still due, this comes straight
 * back for another pass instead of arming the timer — a mass-expiry burst then drains as a series of
 * short scripts rather than one long one that blocks Redis. Going through the timer instead would
 * add up to {@code delayedDebounce} of latency per batch, which over a large burst is substantial.
 *
 * <p>The raise runs on a supplied executor (not the timer's scheduler thread), per the design's
 * "hand off heavy work" rule.
 *
 * <p><b>A failed raise is retried.</b> {@link EagerTimer} re-arms at {@code nearTermWindow} before
 * invoking the raise, so a failure degrades to a poll rather than a stall — the right shape, but at
 * the 20-minute default it means one transient Redis error delays every due job by up to 20 minutes.
 * Worse, the very first raise comes from {@link #start()} rather than a timer tick, so a failure
 * there leaves <i>no</i> timer armed at all and the instance stops promoting delayed jobs
 * indefinitely, until some other event happens to arm it. Both are closed by always arming a retry
 * on failure.
 *
 * <p>bee-queue retries immediately, but only when the connection was aborted, and unboundedly — so a
 * sustained outage spins as fast as connections fail. This keeps its fast recovery for that case
 * (bounded to a few attempts) and falls back to exponential backoff for everything else, which is
 * also what covers the errors bee-queue does not retry at all.
 */
final class DelayedJobActivator {

	private final EagerTimer timer;
	private final Supplier<RaiseOutcome> raiseFn;
	private final IntConsumer onRaised;
	private final Executor executor;
	private final Consumer<Throwable> errorSink;
	private final long initialFailureDelayMillis;

	/** Consecutive failed raises; reset by the first success. Drives the retry backoff. */
	private final AtomicInteger consecutiveFailures = new AtomicInteger();

	private volatile boolean stopped;

	/** Immediate retries allowed for an aborted connection before falling back to backoff. */
	private static final int IMMEDIATE_ABORT_RETRIES = 3;

	/** Ceiling on the retry backoff, matching {@code WorkerLoop}'s. */
	private static final long MAX_FAILURE_DELAY_MILLIS = 30_000;

	public DelayedJobActivator(long maxDelayMillis, Clock clock, Supplier<RaiseOutcome> raiseFn,
							   IntConsumer onRaised, Executor executor, Consumer<Throwable> errorSink,
							   long initialFailureDelayMillis) {
		this.raiseFn = raiseFn;
		this.onRaised = onRaised;
		this.executor = executor;
		this.errorSink = errorSink;
		this.initialFailureDelayMillis = initialFailureDelayMillis;
		this.timer = new EagerTimer(maxDelayMillis, clock, this::onTrigger);
	}

	/** Do an initial raise and arm the timer for the next job. */
	public void start() {
		raiseNow();
	}

	/**
	 * Re-derive the next activation from Redis now.
	 *
	 * <p>For when a hint may have been missed rather than a specific time being known.
	 * {@code earlierDelayed} is fire-and-forget: if the subscription was down when a producer
	 * published, that hint is gone and no retry is possible, because nobody knows it existed. What
	 * <em>is</em> possible is re-reading the source of truth — the {@code delayed} zset — which is
	 * exactly what a raise does: it promotes anything now due and re-arms from the real next due
	 * time. So a resubscribe closes the gap to reconnect latency instead of leaving it at
	 * {@code nearTermWindow}.
	 */
	public void resync() {
		submit();
	}

	/** Bring activation forward to {@code time} (absolute ms); ignored if not sooner. */
	public void schedule(long time) {
		timer.schedule(time);
	}

	public void stop() {
		stopped = true;
		timer.stop();
	}

	private void onTrigger() {
		// Offload the blocking Redis work from the scheduler thread.
		submit();
	}

	private void submit() {
		if (stopped) {
			return;
		}
		try {
			executor.execute(this::raiseNow);
		} catch (RejectedExecutionException ignored) {
			// Executor shut down during close; nothing left to activate.
		}
	}

	private void raiseNow() {
		if (stopped) {
			return;
		}
		try {
			RaiseOutcome outcome = raiseFn.get();
			// Reset here, not further down: a morePending outcome returns early, and it is still a
			// success. Resetting after that branch meant an intermittent failure during a mass-expiry
			// drain escalated the backoff monotonically to the cap while most raises were succeeding,
			// throttling the very drain the per-run cap exists to keep responsive.
			consecutiveFailures.set(0);
			if (outcome.raised() > 0) {
				onRaised.accept(Math.clamp(outcome.raised(), 0, Integer.MAX_VALUE));
			}
			if (outcome.morePending()) {
				// Cap reached with work still due: come back immediately.
				submit();
				return;
			}
			timer.schedule(outcome.nextTermMillis());
		} catch (Throwable t) {
			errorSink.accept(t);
			retryAfterFailure(t);
		}
	}

	/**
	 * Arrange another attempt after a failed raise. Always arranges one: leaving the timer wherever it
	 * happens to be is what turns a transient error into a 20-minute delay, or — on the
	 * {@link #start()} path, where no tick has armed anything — into an indefinite one.
	 */
	private void retryAfterFailure(Throwable failure) {
		if (stopped) {
			return;
		}
		int failures = consecutiveFailures.incrementAndGet();
		if (isConnectionAborted(failure) && failures <= IMMEDIATE_ABORT_RETRIES) {
			// bee-queue's fast path: the command was discarded because the connection went away, so
			// the next one may well succeed. Bounded, unlike bee-queue's unbounded recursion, so a
			// sustained outage falls through to the backoff below instead of spinning.
			submit();
			return;
		}
		timer.scheduleIn(backoffMillis(failures));
	}

	/** Exponential from {@code initialRedisFailureRetryDelay}, capped — same shape as WorkerLoop's. */
	private long backoffMillis(int failures) {
		long delay = initialFailureDelayMillis;
		for (int i = 1; i < failures && delay < MAX_FAILURE_DELAY_MILLIS; i++) {
			delay *= 2;
		}
		return Math.clamp(delay, 1, MAX_FAILURE_DELAY_MILLIS);
	}

	/**
	 * Did the command fail because the connection went away, rather than because Redis rejected it?
	 *
	 * <p>The Redisson counterpart of node_redis' {@code AbortError}, which is what bee-queue retries
	 * on. Deliberately excludes the timeouts and {@code LOADING}/{@code OOM}/{@code NOSCRIPT} replies:
	 * those mean the server answered, so an immediate retry is unlikely to fare better and the
	 * backoff path is the right one. Walks the cause chain because Redisson wraps these in
	 * {@link CompletionException} when a future is joined.
	 */
	private boolean isConnectionAborted(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
			String name = t.getClass().getSimpleName();
			if (name.equals("RedisConnectionException")
					|| name.equals("WriteRedisConnectionException")
					|| name.equals("RedisReconnectedException")) {
				return true;
			}
		}
		return false;
	}
}
