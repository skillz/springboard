package com.springboard.redis.queue;

/**
 * Abstraction over "now" and one-shot timers, so {@link EagerTimer} can run against real wall-clock
 * time in production and a deterministic virtual clock in tests.
 */
interface Clock {

	/** Current time in epoch milliseconds. */
	long now();

	/** Schedule {@code task} to run after {@code delayMillis}; the returned handle can cancel it. */
	Handle setTimeout(Runnable task, long delayMillis);

	/** Cancellation handle for a scheduled task. */
	interface Handle {
		void cancel();
	}
}
