package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * End-to-end tests against a real Redis, covering the full job lifecycle: processing, delayed
 * activation, retries/backoff, terminal failure, removeOnSuccess, inspection, and pub/sub events.
 * Runs against Redis in Docker ({@code TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
class QueueIntegrationTest {

	private QueueSettings.Builder settings() {
		return QueueTestSupport.settings();
	}

	@Test
	void processesAJobAndReportsSucceeded() {
		Queue<String> queue = Queue.create("it-basic", String.class, settings().removeOnSuccess(false).build());
		try {
			AtomicReference<Object> result = new AtomicReference<>();
			CountDownLatch done = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onSucceeded(Job<String> job, Object value) {
					result.set(value);
					done.countDown();
				}
			});

			queue.process(job -> "handled:" + job.getData());
			queue.createJob("hello").save();

			awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
			assertThat(result.get()).isEqualTo("handled:hello");

			HealthCheck health = queue.checkHealth();
			assertThat(health.succeeded()).isEqualTo(1);
			assertThat(health.waiting()).isEqualTo(0);
			assertThat(health.active()).isEqualTo(0);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void processesADelayedJobOnlyAfterItsTime() {
		Queue<String> queue = Queue.create("it-delayed",
				String.class, settings().activateDelayedJobs(true).build());
		try {
			AtomicBoolean processed = new AtomicBoolean(false);
			queue.process(job -> {
				processed.set(true);
				return null;
			});

			queue.createJob("later").delayFor(Duration.ofMillis(700)).save();

			// Not processed well before its scheduled time.
			sleep(250);
			assertThat(processed.get()).as("delayed job ran too early").isFalse();

			awaitUntil(Duration.ofSeconds(10), processed::get);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void retriesAFailingJobThenSucceeds() {
		Queue<String> queue = Queue.create("it-retry", String.class, settings().build());
		try {
			AtomicInteger attempts = new AtomicInteger();
			AtomicInteger retrying = new AtomicInteger();
			CountDownLatch done = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onRetrying(Job<String> job, Throwable error) {
					retrying.incrementAndGet();
				}

				@Override
				public void onSucceeded(Job<String> job, Object value) {
					done.countDown();
				}
			});

			queue.process(job -> {
				if (attempts.incrementAndGet() == 1) {
					throw new RuntimeException("first attempt fails");
				}
				return "ok";
			});
			queue.createJob("retry-me").retries(1).save();

			awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
			assertThat(attempts.get()).isEqualTo(2);
			awaitUntil(Duration.ofSeconds(2), () -> retrying.get() == 1);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void failsTerminallyIntoTheFailedSet() {
		Queue<String> queue = Queue.create("it-failed", String.class, settings().build());
		try {
			CountDownLatch fatal = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onFailedFatal(Job<String> job, Throwable error) {
					fatal.countDown();
				}
			});

			queue.process(job -> {
				throw new RuntimeException("boom");
			});
			queue.createJob("doomed").save();

			awaitUntil(Duration.ofSeconds(15), () -> fatal.getCount() == 0);
			awaitUntil(Duration.ofSeconds(2), () -> queue.checkHealth().failed() == 1);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void removeOnSuccessKeepsTheSucceededSetEmpty() {
		Queue<String> queue = Queue.create("it-removeonsuccess",
				String.class, settings().removeOnSuccess(true).build());
		try {
			CountDownLatch done = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onSucceeded(Job<String> job, Object value) {
					done.countDown();
				}
			});

			queue.process(job -> "done");
			queue.createJob("ephemeral").save();

			awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
			awaitUntil(Duration.ofSeconds(2), () -> queue.checkHealth().succeeded() == 0);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void getJobsReturnsWaitingJobs() {
		Queue<String> queue = Queue.create("it-getjobs", String.class, settings().build());
		try {
			queue.createJob("a").save();
			queue.createJob("b").save();

			List<Job<String>> waiting = queue.getJobs(JobState.WAITING, 0, 100);
			assertThat(waiting.size()).isEqualTo(2);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * {@code JobState} makes an unknown-name typo a compile error, but a well-typed constant from
	 * the wrong bucket (a set type passed to the list/zset method, or vice versa) is still only
	 * catchable at runtime — no enum split removes that, since {@link JobState#SUCCEEDED} is a
	 * perfectly valid constant, just not one {@code getJobs} can serve.
	 */
	@Test
	void getJobsRejectsASetTypeAndGetJobsFromSetRejectsAListType() {
		Queue<String> queue = Queue.create("it-getjobs-wrongbucket", String.class, settings().build());
		try {
			assertThatThrownBy(() -> queue.getJobs(JobState.SUCCEEDED, 0, 100)).isInstanceOf(IllegalArgumentException.class);
			assertThatThrownBy(() -> queue.getJobsFromSet(JobState.WAITING, 100)).isInstanceOf(IllegalArgumentException.class);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void remoteEventReachesASeparateSubscriber() {
		Queue<String> worker = Queue.create("it-events", String.class, settings().build());
		Queue<String> watcher = Queue.create("it-events",
				String.class, settings().isWorker(false).build());
		try {
			CountDownLatch seen = new CountDownLatch(1);
			AtomicReference<Object> remoteResult = new AtomicReference<>();
			watcher.addListener(new QueueListener<>() {
				@Override
				public void onJobSucceeded(String jobId, Object result) {
					remoteResult.set(result);
					seen.countDown();
				}
			});

			worker.process(job -> "value:" + job.getData());
			worker.createJob("x").save();

			awaitUntil(Duration.ofSeconds(15), () -> seen.getCount() == 0);
			assertThat(remoteResult.get()).isEqualTo("value:x");
		} finally {
			worker.destroy();
			worker.close();
			watcher.close();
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
