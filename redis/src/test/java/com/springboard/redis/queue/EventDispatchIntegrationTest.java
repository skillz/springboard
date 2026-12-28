package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * P7 — the event receive path: decoding must not run on Redisson's I/O threads, the dispatch queue
 * must shed load rather than grow without bound, and a mass reclaim must not flood it.
 */
@Testcontainers(disabledWithoutDocker = true)
class EventDispatchIntegrationTest {

	/**
	 * Regression guard: listener callbacks run on the queue's own dispatcher thread, never on a
	 * Redisson I/O thread.
	 *
	 * <p>Scope note — this was already true before P7 (the old code also handed callbacks to
	 * {@code tq-events}); what P7 moved off the I/O thread was the <b>JSON decode</b> and the cache
	 * update that preceded the hand-off. That relocation is not observable through the public API,
	 * so it is verified by inspection: the topic listener lambda now contains nothing but
	 * {@code submitToDispatcher(...)}. This test exists to stop the fan-out thread regressing.
	 */
	@Test
	void listenerCallbacksRunOnTheQueueDispatcherThread() {
		Queue<String> worker = Queue.create("it-dispatch-thread", String.class,
				QueueTestSupport.settings().build());
		Queue<String> watcher = Queue.create("it-dispatch-thread", String.class,
				QueueTestSupport.settings().isWorker(false).build());
		try {
			AtomicReference<String> threadName = new AtomicReference<>();
			CountDownLatch seen = new CountDownLatch(1);
			watcher.addListener(new QueueListener<>() {
				@Override
				public void onJobSucceeded(String jobId, Object result) {
					threadName.set(Thread.currentThread().getName());
					seen.countDown();
				}
			});

			worker.process(job -> "ok");
			worker.createJob("x").save();

			awaitUntil(Duration.ofSeconds(15), () -> seen.getCount() == 0);

			assertThat(threadName.get().startsWith("tq-events")).as("listener ran on '" + threadName.get() + "' — expected the tq-events dispatcher, "
							+ "not a Redisson I/O thread").isTrue();
		} finally {
			worker.destroy();
			worker.close();
			watcher.close();
		}
	}

	/**
	 * A listener that cannot keep up must cause events to be dropped and counted, not queued
	 * without bound. This is the difference between shedding load and an OOM.
	 */
	@Test
	void slowListenerCausesCountedDropsRatherThanUnboundedGrowth() {
		Queue<String> queue = Queue.create("it-dispatch-bound", String.class,
				QueueTestSupport.settings().isWorker(false).eventDispatchQueueCapacity(4).build());
		try {
			CountDownLatch release = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onJobProgress(String jobId, Object progress) {
					try {
						release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
			});

			// Far more events than the queue can hold while the single dispatcher thread is blocked.
			for (int i = 0; i < 500; i++) {
				queue.client().getTopic(queue.keys().events(), StringCodec.INSTANCE)
						.publish("{\"id\":\"j" + i + "\",\"event\":\"progress\",\"data\":" + i + "}");
			}

			awaitUntil(Duration.ofSeconds(15), () -> queue.droppedEvents() > 0);
			release.countDown();

			assertThat(queue.droppedEvents() > 0).as("expected dropped events to be counted once the bounded queue filled").isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** A mass reclaim must arrive as one batched callback, not one callback per job id. */
	@Test
	void stalledJobsArriveAsASingleBatch() {
		Queue<String> queue = Queue.create("it-stalled-batch", String.class,
				QueueTestSupport.settings().isWorker(false)
						.stallInterval(Duration.ofMillis(200)).build());
		try {
			List<List<String>> batches = new CopyOnWriteArrayList<>();
			queue.addListener(new QueueListener<>() {
				@Override
				public void onStalled(List<String> jobIds) {
					batches.add(jobIds);
				}
			});

			for (int i = 0; i < 5; i++) {
				Job<String> job = queue.createJob("orphan" + i).save();
				String id = job.getId();
				queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).remove(id);
				queue.client().getList(queue.keys().active(), StringCodec.INSTANCE).add(id);
				queue.client().getSet(queue.keys().stalling(), StringCodec.INSTANCE).add(id);
			}

			int reclaimed = queue.checkStalledJobs();
			assertThat(reclaimed).isEqualTo(5);

			awaitUntil(Duration.ofSeconds(10), () -> !batches.isEmpty());

			assertThat(batches.size()).isEqualTo(1);
			assertThat(batches.getFirst().size()).as("batch should carry every reclaimed id").isEqualTo(5);
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
