package com.springboard.redis.queue;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Production {@link Clock} backed by wall-clock time and a single-threaded scheduler. The scheduler
 * thread only arms/fires the timer; the {@code onTrigger} callback should hand heavy work off to
 * another thread (see {@code DelayedJobActivator}).
 */
final class SystemClock implements Clock, AutoCloseable {

	private final ScheduledExecutorService scheduler;

	public SystemClock() {
		this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "eager-timer");
			t.setDaemon(true);
			return t;
		});
	}

	@Override
	public long now() {
		return System.currentTimeMillis();
	}

	@Override
	public Handle setTimeout(Runnable task, long delayMillis) {
		ScheduledFuture<?> future = scheduler.schedule(task, Math.max(0, delayMillis), TimeUnit.MILLISECONDS);
		return () -> future.cancel(false);
	}

	@Override
	public void close() {
		scheduler.shutdownNow();
	}
}
