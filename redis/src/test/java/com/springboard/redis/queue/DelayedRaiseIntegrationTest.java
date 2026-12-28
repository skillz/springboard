package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.redisson.api.RScript;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * P1: {@code raiseDelayedJobs} is bounded per invocation, so a mass-expiry burst cannot block Redis
 * inside one atomic script — and the bound must not strand jobs.
 */
@Testcontainers(disabledWithoutDocker = true)
class DelayedRaiseIntegrationTest {

	/** The cap is enforced, reported, and applied without losing the rest of the due set. */
	@Test
	void raiseIsCappedPerInvocationAndReportsMorePending() {
		Queue<String> queue = Queue.create("it-raise-cap",
				String.class, QueueTestSupport.settings().isWorker(false).build());
		try {
			int total = 250;
			int cap = 100;
			for (int i = 0; i < total; i++) {
				queue.client().getScoredSortedSet(queue.keys().delayed(), StringCodec.INSTANCE)
						.add(1_000L + i, "job-" + i);
			}

			Raise first = raise(queue, cap);
			assertThat(first.raised).as("first pass must stop at the cap").isEqualTo(cap);
			assertThat(first.morePending).as("jobs are still due, so morePending must be set").isTrue();
			assertThat(delayedCount(queue)).as("only the raised batch may be removed").isEqualTo(total - cap);
			assertThat(waitingCount(queue)).isEqualTo(cap);

			Raise second = raise(queue, cap);
			assertThat(second.raised).isEqualTo(cap);
			assertThat(second.morePending).isTrue();

			Raise third = raise(queue, cap);
			assertThat(third.raised).as("final pass raises the remainder").isEqualTo(total - 2 * cap);
			assertThat(third.morePending).as("nothing left due, so the caller should arm the timer").isFalse();

			assertThat(delayedCount(queue)).as("every job must be raised, none stranded").isEqualTo(0);
			assertThat(waitingCount(queue)).as("every job must land in waiting exactly once").isEqualTo(total);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** Jobs not yet due are left alone, and nextTerm points at the next one. */
	@Test
	void futureJobsAreNotRaised() {
		Queue<String> queue = Queue.create("it-raise-future",
				String.class, QueueTestSupport.settings().isWorker(false).build());
		try {
			long future = System.currentTimeMillis() + 600_000;
			queue.client().getScoredSortedSet(queue.keys().delayed(), StringCodec.INSTANCE)
					.add(1_000L, "due");
			queue.client().getScoredSortedSet(queue.keys().delayed(), StringCodec.INSTANCE)
					.add(future, "not-due");

			Raise outcome = raise(queue, 10_000);

			assertThat(outcome.raised).isEqualTo(1);
			assertThat(outcome.morePending).isFalse();
			assertThat(outcome.nextTerm).as("nextTerm must point at the remaining job").isEqualTo(future);
			assertThat(delayedCount(queue)).isEqualTo(1);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * End to end: with a cap far below the burst size, the activator must keep re-invoking until the
	 * whole burst has drained and been processed.
	 */
	@Test
	void aBurstLargerThanTheCapFullyDrains() {
		Queue<String> queue = Queue.create("it-raise-burst", String.class,
				QueueTestSupport.settings()
						.activateDelayedJobs(true)
						.maxDelayedRaisePerRun(20)
						.delayedDebounce(Duration.ofMillis(50))
						.build());
		try {
			int total = 200;
			AtomicInteger processed = new AtomicInteger();
			queue.process(4, job -> {
				processed.incrementAndGet();
				return null;
			});

			for (int i = 0; i < total; i++) {
				queue.createJob("t" + i).delayFor(Duration.ofMillis(300)).save();
			}

			awaitUntil(Duration.ofSeconds(30), () -> processed.get() == total);
			awaitUntil(Duration.ofSeconds(5), () -> delayedCount(queue) == 0);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	private record Raise(long raised, long nextTerm, boolean morePending) {
	}

	private Raise raise(Queue<String> queue, int cap) {
		Object result = queue.lua().eval("raiseDelayedJobs", RScript.ReturnType.LIST,
				List.of(queue.keys().delayed(), queue.keys().waiting()),
				String.valueOf(System.currentTimeMillis()),
				String.valueOf(queue.settings().getDelayedDebounce().toMillis()),
				String.valueOf(cap));
		List<?> list = (List<?>) result;
		return new Raise(
				Long.parseLong(String.valueOf(list.get(0))),
				Long.parseLong(String.valueOf(list.get(1))),
				Long.parseLong(String.valueOf(list.get(2))) == 1);
	}

	private int delayedCount(Queue<String> queue) {
		return queue.client().getScoredSortedSet(queue.keys().delayed(), StringCodec.INSTANCE).size();
	}

	private int waitingCount(Queue<String> queue) {
		return queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).size();
	}
}
