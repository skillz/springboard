package com.springboard.redis.queue;


import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The heartbeat's liveness guarantee: every in-flight job must have its id cleared from the
 * {@code stalling} set at least once per {@code stallInterval}. If it doesn't,
 * {@code checkStalledJobs} re-queues a job that is still running and it executes twice.
 */
class StalledJobMonitorTest {

	/**
	 * Regression: with a scheduled task per job on a shared pool, 40 in-flight jobs and a 100ms
	 * Redis round trip starved every heartbeat to a ~2.6s gap against a 1s {@code stallInterval}.
	 * One batched call per tick keeps the worst gap inside the interval regardless of job count.
	 */
	@Test
	void heartbeatKeepsUpWithManyInFlightJobsAndSlowRedis() {
		long stallInterval = 1000;
		int inFlight = 40;
		long redisLatencyMillis = 100;
		long observeMillis = 4000;

		Map<String, List<Long>> beats = new ConcurrentHashMap<>();
		long start = System.nanoTime();

		StalledJobMonitor monitor = new StalledJobMonitor(
				stallInterval,
				() -> { },
				ids -> {
					sleep(redisLatencyMillis);
					long now = System.nanoTime();
					for (String id : ids) {
						beats.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>()).add(now);
					}
				},
				t -> { });

		try {
			monitor.startPeriodic();
			for (int i = 0; i < inFlight; i++) {
				monitor.register("job-" + i);
			}
			sleep(observeMillis);
		} finally {
			monitor.stop();
		}

		long end = start + TimeUnit.MILLISECONDS.toNanos(observeMillis);
		long worstGap = 0;
		for (int i = 0; i < inFlight; i++) {
			long previous = start;
			for (long beat : beats.getOrDefault("job-" + i, List.of())) {
				worstGap = Math.max(worstGap, TimeUnit.NANOSECONDS.toMillis(beat - previous));
				previous = beat;
			}
			worstGap = Math.max(worstGap, TimeUnit.NANOSECONDS.toMillis(end - previous));
		}

		assertThat(worstGap <= stallInterval).as("a job went " + worstGap + "ms without a heartbeat (stallInterval=" + stallInterval
						+ "ms) — checkStalledJobs would re-queue it while it is still running").isTrue();
	}

	/** One batched call per tick, not one per job — otherwise Redis load scales with concurrency. */
	@Test
	void heartbeatIssuesOneBatchedCallPerTick() {
		AtomicInteger calls = new AtomicInteger();
		Set<Integer> batchSizes = ConcurrentHashMap.newKeySet();

		StalledJobMonitor monitor = new StalledJobMonitor(
				200,
				() -> { },
				ids -> {
					calls.incrementAndGet();
					batchSizes.add(ids.size());
				},
				t -> { });

		try {
			for (int i = 0; i < 25; i++) {
				monitor.register("job-" + i);
			}
			monitor.startPeriodic();
			sleep(350);
		} finally {
			monitor.stop();
		}

		assertThat(calls.get() >= 1 && calls.get() <= 6).isTrue();
		assertThat(batchSizes).as("every tick should clear all 25 ids in one call").isEqualTo(Set.of(25));
	}

	/** A finished job must stop being heartbeaten, or it keeps costing Redis work forever. */
	@Test
	void unregisteredJobsAreNoLongerHeartbeaten() {
		Map<String, Integer> counts = new ConcurrentHashMap<>();
		StalledJobMonitor monitor = new StalledJobMonitor(
				200,
				() -> { },
				ids -> ids.forEach(id -> counts.merge(id, 1, Integer::sum)),
				t -> { });

		int afterUnregister;
		try {
			monitor.startPeriodic();
			monitor.register("gone");
			sleep(250);
			monitor.unregister("gone");
			afterUnregister = counts.getOrDefault("gone", 0);
			sleep(400);
		} finally {
			monitor.stop();
		}

		assertThat(counts.getOrDefault("gone", 0)).as("heartbeat kept firing for an unregistered job").isEqualTo(afterUnregister);
	}

	/**
	 * The check must not poll on the {@code stallBlock} TTL itself. The script sets that key with
	 * {@code PX stallInterval NX}, so a period equal to the interval races the expiry and detection
	 * latency drifts between 1x and 2x.
	 */
	@Test
	void checkPeriodIsHalfTheStallInterval() {
		StalledJobMonitor monitor = new StalledJobMonitor(5000, () -> { }, ids -> { }, t -> { });
		try {
			assertThat(monitor.heartbeatPeriodMillis()).isEqualTo(2500);
		} finally {
			monitor.stop();
		}
	}

	private void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
