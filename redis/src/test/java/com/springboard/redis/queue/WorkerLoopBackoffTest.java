package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;

/**
 * The fetcher's failure backoff, asserted as arithmetic rather than through a real Redis outage.
 *
 * <p>This exists because the sequence used to be computed inside {@code sleepBackoff}, which is
 * private and sleeps — untestable, which is how it shipped unable to grow from zero. It used
 * {@code previousDelayMillis == 0} to mean "no failure yet", the same value a zero
 * {@code initialFailureDelay} produces, so a zero delay read as "first failure" on every iteration
 * and the fetcher span at 0ms against an already-failing Redis, forever.
 *
 * <p>Needs no Redis and no sleeping, so it runs on every build, Docker or not.
 */
class WorkerLoopBackoffTest {

	private static final long NO_PREVIOUS_FAILURE = -1L;
	private static final long CAP_MILLIS = 30_000L;

	/**
	 * Construction only touches {@code getBlockingQueue}; nothing here starts a fetcher.
	 *
	 * <p>The keys come from {@link RedisKeys} rather than string literals even though nothing is
	 * written: a literal {@code "Queue:t:waiting"} would keep passing if the {@code Queue:} prefix
	 * ever moved, which is exactly the drift {@code CacheKeyFormatter} exists to prevent.
	 */
	private WorkerLoop loopWithInitialDelay(Duration initialFailureDelay) {
		RedissonClient client = mock(RedissonClient.class);
		org.mockito.Mockito.when(client.getBlockingQueue(org.mockito.ArgumentMatchers.anyString(),
						org.mockito.ArgumentMatchers.any(Codec.class)))
				.thenReturn(mock(RBlockingQueue.class));
		RedisKeys keys = new RedisKeys("worker-loop-backoff-test");
		return new WorkerLoop(client, keys.waiting(), keys.active(), 1,
				Duration.ofSeconds(1), initialFailureDelay, id -> { }, t -> { });
	}

	private List<Long> sequence(WorkerLoop loop, int steps) {
		List<Long> delays = new ArrayList<>(steps);
		long previous = NO_PREVIOUS_FAILURE;
		for (int i = 0; i < steps; i++) {
			previous = loop.nextBackoffMillis(previous);
			delays.add(previous);
		}
		return delays;
	}

	@Test
	void doublesFromTheConfiguredDelayAndStopsAtTheCap() {
		List<Long> delays = sequence(loopWithInitialDelay(Duration.ofSeconds(1)), 8);

		assertThat(delays).containsExactly(1_000L, 2_000L, 4_000L, 8_000L, 16_000L,
				CAP_MILLIS, CAP_MILLIS, CAP_MILLIS);
	}

	/**
	 * The regression. A zero initial delay is rejected by both {@link QueueSettings} and
	 * {@code QueueConfig} now, but this constructor is reachable directly, so the sequence has
	 * to be well-behaved on its own: never zero, and still growing to the cap.
	 */
	@Test
	void aZeroInitialDelayStillGrowsAndNeverReturnsZero() {
		List<Long> delays = sequence(loopWithInitialDelay(Duration.ZERO), 20);

		assertThat(delays).doesNotContain(0L);
		assertThat(delays).startsWith(1L, 2L, 4L, 8L);
		assertThat(delays.getLast()).isEqualTo(CAP_MILLIS);
	}

	@Test
	void aNegativeInitialDelayIsFlooredRatherThanSlepUpon() {
		assertThat(loopWithInitialDelay(Duration.ofMillis(-5)).nextBackoffMillis(NO_PREVIOUS_FAILURE))
				.isEqualTo(1L);
	}

	/** A success resets to the sentinel, and the next failure must restart the sequence, not resume it. */
	@Test
	void aResetRestartsAtTheConfiguredDelay() {
		WorkerLoop loop = loopWithInitialDelay(Duration.ofSeconds(1));
		long afterSeveralFailures = 8_000L;

		assertThat(loop.nextBackoffMillis(afterSeveralFailures)).isEqualTo(16_000L);
		assertThat(loop.nextBackoffMillis(NO_PREVIOUS_FAILURE)).isEqualTo(1_000L);
	}
}
