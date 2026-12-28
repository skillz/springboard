package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Parity scenarios for processing: concurrency, exponential backoff, stalled-job recovery,
 * batch save, and startup consumption of pre-existing jobs. Runs under Failsafe ({@code mvn verify}).
 */
@Testcontainers(disabledWithoutDocker = true)
class ProcessingIntegrationTest {

	@Test
	void processesManyJobsConcurrently() {
		Queue<Integer> queue = Queue.create("it-concurrency", Integer.class, QueueTestSupport.settings().removeOnSuccess(false).build());
		try {
			int total = 40;
			AtomicInteger processed = new AtomicInteger();
			queue.process(4, job -> {
				Thread.sleep(15);
				processed.incrementAndGet();
				return null;
			});
			for (int i = 0; i < total; i++) {
				queue.createJob(i).save();
			}

			awaitUntil(Duration.ofSeconds(20), () -> processed.get() == total);
			awaitUntil(Duration.ofSeconds(3), () -> queue.checkHealth().succeeded() == total);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void exponentialBackoffRetriesUntilSuccess() {
		Queue<String> queue = Queue.create("it-expo",
				String.class, QueueTestSupport.settings().activateDelayedJobs(true).build());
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
				if (attempts.incrementAndGet() < 3) {
					throw new RuntimeException("fail #" + attempts.get());
				}
				return "ok";
			});
			queue.createJob("x").retries(2).backoff("exponential", 40).save();

			awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
			assertThat(attempts.get()).isEqualTo(3);
			awaitUntil(Duration.ofSeconds(2), () -> retrying.get() == 2);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void recoversAStalledJob() {
		Queue<String> queue = Queue.create("it-stall",
				String.class, QueueTestSupport.settings().stallInterval(Duration.ofMillis(300)).build());
		try {
			// Seed a job as if a crashed worker left it in `active` and marked in `stalling`.
			queue.createJob("orphan").setId("orphan-1").save();
			queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).remove("orphan-1");
			queue.client().getList(queue.keys().active(), StringCodec.INSTANCE).add("orphan-1");
			queue.client().getSet(queue.keys().stalling(), StringCodec.INSTANCE).add("orphan-1");

			CountDownLatch stalled = new CountDownLatch(1);
			CountDownLatch done = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onStalled(java.util.List<String> jobIds) {
					if (jobIds.contains("orphan-1")) {
						stalled.countDown();
					}
				}

				@Override
				public void onSucceeded(Job<String> job, Object value) {
					done.countDown();
				}
			});

			queue.process(job -> "recovered");

			awaitUntil(Duration.ofSeconds(15), () -> stalled.getCount() == 0);
			awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void saveAllPersistsEveryJob() {
		Queue<String> queue = Queue.create("it-saveall", String.class, QueueTestSupport.settings().build());
		try {
			List<Job<String>> batch = List.of(
					queue.createJob("a"), queue.createJob("b"), queue.createJob("c"));
			Map<Job<String>, Throwable> errors = queue.saveAll(batch);

			assertThat(errors.isEmpty()).isTrue();
			for (Job<String> job : batch) {
				assertThat(job.getId()).isNotNull();
			}
			assertThat(queue.checkHealth().waiting()).isEqualTo(3);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void processesPreExistingJobsOnStartup() {
		Queue<String> queue = Queue.create("it-startup", String.class, QueueTestSupport.settings().build());
		try {
			queue.createJob("p1").save();
			queue.createJob("p2").save();
			queue.createJob("p3").save();

			AtomicInteger processed = new AtomicInteger();
			queue.process(job -> {
				processed.incrementAndGet();
				return null;
			});

			awaitUntil(Duration.ofSeconds(15), () -> processed.get() == 3);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void processesViaWorkerBuilder() {
		Queue<String> queue = Queue.create("it-builder", String.class, QueueTestSupport.settings().build());
		try {
			CountDownLatch done = new CountDownLatch(1);
			AtomicReference<Object> result = new AtomicReference<>();

			queue.newWorker()
					.concurrency(2)
					.handler(job -> "handled:" + job.getData())   // typed handler: returns String
					.onSucceeded((job, value) -> {
						result.set(value);
						done.countDown();
					})
					.start();

			queue.createJob("hi").save();

			awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
			assertThat(result.get()).isEqualTo("handled:hi");
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
