package com.springboard.redis.queue;

import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.redisson.api.RTopic;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The job cache, timeouts and failure callbacks under the conditions the review measured them failing. */
@Testcontainers(disabledWithoutDocker = true)
class QueueFixesIntegrationTest {

	/**
	 * A job can finish on another pod, and its event arrive, before the producer has put it in its
	 * cache. The late put must not stick: nothing would ever evict it, and getJob would keep
	 * answering CREATED for a job that succeeded.
	 */
	@Test
	void aJobWhoseSucceededEventArrivesBeforeItIsCached_isNotLeftInTheCache() throws InterruptedException {
		Queue<String> producer = Queue.create("it-fix-cache-race", String.class,
				QueueTestSupport.settings().isWorker(false).storeJobs(true).build());
		try {
			String id = "early-1";
			CountDownLatch markerSeen = new CountDownLatch(1);
			producer.addListener(new QueueListener<>() {
				@Override
				public void onJobProgress(String jobId, Object progress) {
					markerSeen.countDown();
				}
			});
			RTopic events = QueueTestSupport.sharedClient().getTopic(producer.keys().events(), StringCodec.INSTANCE);
			events.publish("{\"id\":\"" + id + "\",\"event\":\"succeeded\",\"data\":null}");
			// One dispatcher thread handles events in order: once the marker is seen, the succeeded
			// event before it has been fully handled.
			events.publish("{\"id\":\"marker\",\"event\":\"progress\",\"data\":1}");
			assertThat(markerSeen.await(5, TimeUnit.SECONDS)).isTrue();

			producer.createJob("x").setId(id).save();

			assertThat(producer.jobs).doesNotContainKey(id);
		} finally {
			producer.destroy();
			producer.close();
		}
	}

	/** A job read after it finished gets no further event, so caching it would keep it forever. */
	@Test
	void getJobOnAFinishedJob_returnsItsRealStatus_andDoesNotCacheIt() {
		Queue<String> worker = Queue.create("it-fix-cache-terminal", String.class,
				QueueTestSupport.settings().removeOnSuccess(false).build());
		Queue<String> producer = Queue.create("it-fix-cache-terminal", String.class,
				QueueTestSupport.settings().isWorker(false).getEvents(false).storeJobs(true).build());
		try {
			worker.process(job -> "ok");
			String id = worker.createJob("x").save().getId();
			awaitUntil(Duration.ofSeconds(10), () -> worker.isInSet("succeeded", id));

			assertThat(producer.getJob(id).getStatus()).isEqualTo(JobStatus.SUCCEEDED);
			assertThat(producer.jobs).doesNotContainKey(id);
		} finally {
			worker.destroy();
			worker.close();
			producer.close();
		}
	}

	/**
	 * A timed-out handler that ignores the interrupt keeps running, and it has to keep its
	 * concurrency slot: otherwise every timeout starts another job beside it, and a hung downstream
	 * piles up handlers without bound.
	 */
	@Test
	void timedOutHandlersThatIgnoreInterrupts_neverRunMoreThanConcurrencyAtOnce() {
		Queue<String> queue = Queue.create("it-fix-timeout-slot", String.class,
				QueueTestSupport.settings().closeTimeout(Duration.ofSeconds(10)).build());
		AtomicInteger running = new AtomicInteger();
		AtomicInteger maxRunning = new AtomicInteger();
		AtomicInteger finished = new AtomicInteger();
		try {
			queue.process(1, job -> {
				maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
				long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
				while (System.nanoTime() < until) {
					Thread.onSpinWait();
				}
				running.decrementAndGet();
				finished.incrementAndGet();
				return null;
			});
			for (int i = 0; i < 4; i++) {
				queue.createJob("j" + i).timeout(50).save();
			}

			awaitUntil(Duration.ofSeconds(15), () -> finished.get() == 4);
			assertThat(maxRunning.get()).isEqualTo(1);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * A slow success listener fills the shared, shedding dispatcher. A failure callback must still
	 * arrive: it goes through its own queue, which makes the worker wait rather than drop it.
	 */
	@Test
	void failureCallbacks_areNotShed_whileASlowListenerDropsSuccessEvents() throws InterruptedException {
		Queue<String> queue = Queue.create("it-fix-failure-callbacks", String.class,
				QueueTestSupport.settings().getEvents(false).eventDispatchQueueCapacity(2).build());
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger fatal = new AtomicInteger();
		AtomicInteger failed = new AtomicInteger();
		try {
			queue.addListener(new QueueListener<>() {
				@Override
				public void onSucceeded(Job<String> job, Object result) {
					try {
						release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}

				@Override
				public void onFailed(Job<String> job, Throwable error) {
					failed.incrementAndGet();
					throw new IllegalStateException("a listener that throws in onFailed");
				}

				@Override
				public void onFailedFatal(Job<String> job, Throwable error) {
					fatal.incrementAndGet();
				}
			});
			queue.process(4, job -> {
				if (job.getData().startsWith("fail")) {
					throw new IllegalStateException("boom");
				}
				return null;
			});
			for (int i = 0; i < 40; i++) {
				queue.createJob("ok" + i).save();
			}
			for (int i = 0; i < 10; i++) {
				queue.createJob("fail" + i).save();
			}

			awaitUntil(Duration.ofSeconds(15), () -> fatal.get() == 10);
			assertThat(failed.get()).isEqualTo(10);
			assertThat(queue.droppedEvents()).as("success events were shed meanwhile").isPositive();
		} finally {
			release.countDown();
			queue.destroy();
			queue.close();
		}
	}

	/** Each queue worker's fetchers count against its client's pool until the queue closes. */
	@Test
	void aWorkersFetchers_countAgainstItsClient_untilClose() {
		Queue<String> queue = Queue.create("it-fix-budget", String.class, QueueTestSupport.settings().build());
		int before = WorkerConnectionBudget.SHARED.fetchers(QueueTestSupport.sharedClient());
		queue.process(3, job -> null);

		assertThat(WorkerConnectionBudget.SHARED.fetchers(QueueTestSupport.sharedClient())).isEqualTo(before + 3);
		queue.close();
		assertThat(WorkerConnectionBudget.SHARED.fetchers(QueueTestSupport.sharedClient())).isEqualTo(before);
	}
}
