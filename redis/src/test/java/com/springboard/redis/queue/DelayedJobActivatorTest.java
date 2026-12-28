package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.redisson.client.RedisConnectionException;
import org.redisson.client.RedisLoadingException;

/**
 * A failed raise must lead to another attempt soon, not at {@code nearTermWindow}.
 *
 * <p>{@link EagerTimer} re-arms at the maximum delay <em>before</em> invoking the raise, so a failure
 * degrades to a poll rather than a stall. That is the right shape, but at the 20-minute default it
 * means one transient Redis error delays every due job by up to 20 minutes — and on the
 * {@link DelayedJobActivator#start()} path no tick has armed anything at all, so a failure there
 * stops the instance promoting delayed jobs indefinitely.
 *
 * <p>Needs no Redis: the activator takes an injectable {@link Clock} and
 * {@link java.util.concurrent.Executor}, so the whole retry policy is testable with a virtual clock,
 * and these run even where Docker is absent — which is the point of the clock being injectable.
 */
class DelayedJobActivatorTest {

	private static final long MAX_DELAY = 20 * 60 * 1000L;   // nearTermWindow default
	private static final long RETRY_DELAY = 1000L;            // initialRedisFailureRetryDelay default

	/** Runs submitted work immediately on the calling thread, so the test stays deterministic. */
	private static final java.util.concurrent.Executor DIRECT = Runnable::run;

	private final List<Throwable> reported = new ArrayList<>();

	private DelayedJobActivator activatorOver(FakeClock clock, Supplier<RaiseOutcome> raise) {
		return new DelayedJobActivator(MAX_DELAY, clock, raise, n -> { }, DIRECT,
				reported::add, RETRY_DELAY);
	}

	/** A raise that fails the first {@code failures} times, then reports nothing due. */
	private Supplier<RaiseOutcome> failsThenSucceeds(AtomicInteger calls, int failures,
															RuntimeException error) {
		return () -> {
			if (calls.incrementAndGet() <= failures) {
				throw error;
			}
			return new RaiseOutcome(0, -1, false);
		};
	}

	@Test
	void aFailedRaiseIsRetriedAfterTheFailureDelay_notAtNearTermWindow() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock,
				failsThenSucceeds(calls, 1, new RedisLoadingException("LOADING")));

		activator.start();
		assertThat(calls.get()).as("the initial raise ran and failed").isEqualTo(1);
		assertThat(reported).as("the failure is still reported, not swallowed").hasSize(1);

		// Well before nearTermWindow: without the retry arm, nothing happens here at all.
		clock.tick(RETRY_DELAY + 50);
		assertThat(calls.get()).as("retried after the failure delay").isEqualTo(2);
	}

	/**
	 * The startup hole. The first raise comes from start(), not a timer tick, so before the fix a
	 * failure there left no armed timer whatsoever — this instance would never promote a delayed job
	 * again, however long you waited.
	 */
	@Test
	void aFailedInitialRaiseStillArmsATimer() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock,
				failsThenSucceeds(calls, 1, new RedisLoadingException("LOADING")));

		activator.start();

		// Advance past the maximum delay. If no timer were armed, calls would stay at 1 forever.
		clock.tick(MAX_DELAY + 1000);
		assertThat(calls.get()).as("start()'s failure must still leave a retry armed").isGreaterThan(1);
	}

	@Test
	void repeatedFailuresBackOffInsteadOfHotLooping() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock,
				() -> {
					calls.incrementAndGet();
					throw new RedisLoadingException("still loading");
				});

		activator.start();
		assertThat(calls.get()).isEqualTo(1);

		// First retry at ~1s, second at ~2s, third at ~4s: after 1s only one more attempt has run.
		clock.tick(RETRY_DELAY + 50);
		assertThat(calls.get()).as("one retry after the first delay").isEqualTo(2);

		clock.tick(RETRY_DELAY + 50);
		assertThat(calls.get()).as("the next delay is longer, so no attempt yet").isEqualTo(2);

		clock.tick(RETRY_DELAY * 2);
		assertThat(calls.get()).as("second retry once the doubled delay elapses").isEqualTo(3);
	}

	@Test
	void anAbortedConnectionIsRetriedImmediately_butBoundedSoItCannotSpin() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock,
				() -> {
					calls.incrementAndGet();
					throw new RedisConnectionException("connection aborted");
				});

		// No clock advance at all: the immediate retries all happen inside start().
		activator.start();

		assertThat(calls.get())
				.as("bee-queue's fast path — retried without waiting — but bounded")
				.isEqualTo(4);   // the initial attempt plus IMMEDIATE_ABORT_RETRIES
		assertThat(calls.get())
				.as("must not spin: further attempts wait for the backoff")
				.isLessThan(10);
	}

	@Test
	void aSuccessResetsTheBackoffSoALaterFailureRetriesQuicklyAgain() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		AtomicInteger failuresToThrow = new AtomicInteger(2);
		DelayedJobActivator activator = activatorOver(clock, () -> {
			calls.incrementAndGet();
			if (failuresToThrow.getAndDecrement() > 0) {
				throw new RedisLoadingException("loading");
			}
			return new RaiseOutcome(0, -1, false);
		});

		activator.start();                      // fail 1
		clock.tick(RETRY_DELAY + 50);           // fail 2
		clock.tick(RETRY_DELAY * 2 + 50);       // success -> counter resets
		int afterRecovery = calls.get();

		// Fail once more. If the counter had not reset, the next retry would be at 8s, not 1s.
		failuresToThrow.set(1);
		clock.tick(MAX_DELAY);                  // the armed poll fires and fails
		clock.tick(RETRY_DELAY + 50);

		assertThat(calls.get())
				.as("post-recovery failure retries at the initial delay again")
				.isGreaterThan(afterRecovery + 1);
	}

	/**
	 * A dropped {@code earlierDelayed} hint cannot be replayed — nobody knows it existed — but the
	 * zset can be re-read. {@code resync()} is what the pub/sub resubscribe hook calls to do that.
	 */
	@Test
	void resyncRaisesImmediatelyWithoutWaitingForTheTimer() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock, () -> {
			calls.incrementAndGet();
			return new RaiseOutcome(0, -1, false);
		});

		activator.resync();

		assertThat(calls.get()).as("resync re-reads the zset there and then").isEqualTo(1);
	}

	@Test
	void resyncAfterStopDoesNothing() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock, () -> {
			calls.incrementAndGet();
			return new RaiseOutcome(0, -1, false);
		});

		activator.stop();
		activator.resync();

		assertThat(calls.get()).as("a late resubscribe callback must not revive a stopped activator")
				.isZero();
	}

	/**
	 * A raise that reports {@code morePending} is a success — the per-run cap was hit with work still
	 * due, so the activator comes straight back. It must reset the failure backoff like any other
	 * success. Before the fix the reset sat after the {@code morePending} early return, so during a
	 * mass-expiry drain an intermittent failure escalated the backoff monotonically to the 30s cap
	 * while most raises were succeeding — throttling exactly the drain the cap exists to keep
	 * responsive.
	 */
	@Test
	void aSuccessfulRaiseDuringABurstResetsTheBackoff() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		// fail, then drain a burst (morePending), then fail again.
		DelayedJobActivator activator = activatorOver(clock, () -> {
			int n = calls.incrementAndGet();
			if (n == 1 || n == 3) {
				throw new RedisLoadingException("loading");
			}
			// n == 2: cap hit, work still due -> success, and submit() calls straight back.
			// Report morePending only once, or the direct executor recurses forever.
			return new RaiseOutcome(10, -1, n == 2);
		});

		activator.start();                 // call 1 fails  -> backoff 1s
		clock.tick(RETRY_DELAY + 50);      // call 2 succeeds with morePending -> resets, submits
										   // call 3 fails  -> must be 1s again, not 2s
		int before = calls.get();
		clock.tick(RETRY_DELAY + 50);

		assertThat(calls.get())
				.as("after a morePending success the next failure retries at the initial delay")
				.isGreaterThan(before);
	}

	@Test
	void stopPreventsAnyFurtherRetry() {
		FakeClock clock = new FakeClock(0);
		AtomicInteger calls = new AtomicInteger();
		DelayedJobActivator activator = activatorOver(clock,
				() -> {
					calls.incrementAndGet();
					throw new RedisLoadingException("loading");
				});

		activator.start();
		int afterStart = calls.get();
		activator.stop();

		clock.tick(MAX_DELAY * 2);
		assertThat(calls.get()).as("no raise attempt after stop()").isEqualTo(afterStart);
	}
}
