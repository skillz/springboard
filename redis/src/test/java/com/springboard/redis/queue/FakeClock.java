package com.springboard.redis.queue;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic virtual clock for {@link EagerTimer} tests. Time only advances via
 * {@link #next()} or {@link #tick(long)}.
 */
final class FakeClock implements Clock {

	private long now;
	private long seq;
	private final List<Timer> timers = new ArrayList<>();

	FakeClock(long start) {
		this.now = start;
	}

	@Override
	public long now() {
		return this.now;
	}

	@Override
	public Handle setTimeout(Runnable task, long delayMillis) {
		Timer timer = new Timer();
		timer.due = now + delayMillis;
		timer.task = task;
		timer.seq = seq++;
		timers.addLast(timer);
		return () -> timer.cancelled = true;
	}

	/** Fire the soonest pending timer, advancing time to it; returns the (new) current time. */
	long next() {
		Timer soonest = soonest();
		if (soonest == null) {
			return now;
		}
		now = soonest.due;
		timers.remove(soonest);
		soonest.task.run();
		return now;
	}

	/** Advance time by {@code ms}, firing any timers that come due along the way. */
	void tick(long ms) {
		long target = now + ms;
		while (true) {
			Timer soonest = soonest();
			if (soonest == null || soonest.due > target) {
				break;
			}
			now = soonest.due;
			timers.remove(soonest);
			soonest.task.run();
		}
		now = target;
	}

	private Timer soonest() {
		Timer best = null;
		for (Timer t : timers) {
			if (t.cancelled) {
				continue;
			}
			if (best == null || t.due < best.due || (t.due == best.due && t.seq < best.seq)) {
				best = t;
			}
		}
		return best;
	}

	private static final class Timer {
		long due;
		long seq;
		Runnable task;
		boolean cancelled;
	}
}
