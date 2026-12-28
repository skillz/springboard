package com.springboard.redis.queue;

import java.util.concurrent.locks.ReentrantLock;

/**
 * A timer that eagerly replaces a pending timer with a sooner one, refuses to set a later timer,
 * and never schedules beyond a maximum delay.
 *
 * <p>{@link #schedule(long)} takes an absolute epoch-millis time. A negative time (the {@code -1}
 * sentinel for "no known next job") means "maximum delay". A time at/in the past
 * fires immediately and then re-arms at the maximum delay. All calls after {@link #stop()} are
 * ignored.
 *
 * <p>Unlike the single-threaded JS original, this is called from several threads (the worker, the
 * pub/sub listener, {@code save()}, and its own trigger), so all state transitions are guarded.
 */
final class EagerTimer {

	private final long maxDelay;
	private final Clock clock;
	private final Runnable onTrigger;
	private final ReentrantLock lock = new ReentrantLock();

	private Long nextTime;
	private Clock.Handle timer;
	private boolean stopped;

	public EagerTimer(long maxDelay, Clock clock, Runnable onTrigger) {
		// Java's long type already excludes NaN/Infinity/fractional maxima; only the
		// positive-integer check remains meaningful.
		if (maxDelay <= 0) {
			throw new IllegalArgumentException("maximum delay must be a positive integer");
		}
		this.maxDelay = maxDelay;
		this.clock = clock;
		this.onTrigger = onTrigger;
	}

	/** Schedule using a boxed time; {@code null} means "maximum delay" (the null/NaN case). */
	public void schedule(Long time) {
		schedule(time == null ? -1L : time.longValue());
	}

	public void schedule(long time) {
		boolean emit = false;
		lock.lock();
		try {
			if (stopped) {
				return;
			}
			long now = clock.now();
			if (time < 0) {
				// Negative signifies maximum delay.
				time = now + maxDelay;
			} else if (time <= now) {
				// In the past: trigger immediately and re-arm at max delay.
				doSchedule(now + maxDelay);
				emit = true;
			} else {
				// Never schedule past the maximum delay.
				time = Math.min(time, now + maxDelay);
			}

			if (!emit && (timer == null || time < nextTime)) {
				// Only overwrite an existing timer with a sooner one.
				doSchedule(time);
			}
		} finally {
			lock.unlock();
		}
		if (emit) {
			onTrigger.run();
		}
	}

	/**
	 * Arm at {@code delayMillis} from now, under the same sooner-wins rules as
	 * {@link #schedule(long)}.
	 *
	 * <p>Exists so callers that want a relative delay don't have to hold a {@link Clock} of their own
	 * and duplicate {@code now()} — the timer stays the single source of time, which is the whole
	 * reason the clock is injectable.
	 */
	public void scheduleIn(long delayMillis) {
		schedule(clock.now() + delayMillis);
	}

	public void stop() {
		lock.lock();
		try {
			cancelTimer();
			stopped = true;
		} finally {
			lock.unlock();
		}
	}

	// --- internals (under lock) ---

	private void doSchedule(long time) {
		cancelTimer();
		nextTime = time;
		long duration = time - clock.now();
		timer = clock.setTimeout(this::trigger, duration);
	}

	private void cancelTimer() {
		if (timer != null) {
			timer.cancel();
			nextTime = null;
			timer = null;
		}
	}

	private void trigger() {
		lock.lock();
		try {
			if (stopped) {
				return;
			}
			long now = clock.now();
			long remaining = (nextTime == null ? 0 : nextTime) - now;
			if (remaining > 0) {
				// Guard against a timer that fired early (scheduler jitter).
				timer = clock.setTimeout(this::trigger, remaining);
				return;
			}
			doSchedule(now + maxDelay);
		} finally {
			lock.unlock();
		}
		onTrigger.run();
	}
}
