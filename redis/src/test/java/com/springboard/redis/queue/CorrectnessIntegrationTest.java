package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Regression coverage for the correctness findings (A2, A4). These are the failure modes that
 * cause a job to run twice or to churn Redis forever, and none of them were reachable from the
 * existing single-consumer, small-N suites.
 */
@Testcontainers(disabledWithoutDocker = true)
class CorrectnessIntegrationTest {

	/**
	 * A4: an id in {@code active} with no entry in the {@code jobs} hash — left behind when a job is
	 * removed after {@code BRPOPLPUSH} handed out its id, or manufactured by {@code retry()} on a
	 * deleted job. It must be dropped, not shuttled between {@code waiting} and {@code active} forever.
	 */
	@Test
	void phantomActiveIdIsDroppedInsteadOfCyclingForever() {
		Queue<String> queue = Queue.create("it-phantom",
				String.class, QueueTestSupport.settings().stallInterval(Duration.ofMillis(300)).build());
		try {
			queue.client().getList(queue.keys().active(), StringCodec.INSTANCE).add("phantom-1");

			queue.process(job -> "never runs");

			awaitUntil(Duration.ofSeconds(15), () ->
					queue.client().getList(queue.keys().active(), StringCodec.INSTANCE).isEmpty()
							&& queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).isEmpty());
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** A4: retrying a job whose data no longer exists must not manufacture a phantom in `waiting`. */
	@Test
	void retryOfARemovedJobDoesNotCreateAPhantom() {
		Queue<String> queue = Queue.create("it-retry-phantom",
				String.class, QueueTestSupport.settings().isWorker(false).build());
		try {
			Job<String> job = queue.createJob("doomed").save();
			String id = job.getId();
			queue.removeJob(id);

			queue.retryJob(id);

			assertThat(queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).isEmpty()).as("retry() on a removed job pushed a phantom id into waiting").isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * A4: {@code removeJob} only clears {@code waiting}/{@code active} when the id is in neither
	 * terminal set, but deletes the job data unconditionally. A retry that left the id in
	 * {@code succeeded} would therefore survive a later remove as a phantom.
	 */
	@Test
	void retryFollowedByRemoveLeavesNoPhantom() {
		// isWorker(false): nothing drains the queue, so this asserts the state retry/remove leave
		// behind rather than the dropPhantomJob safety net that would later clean it up.
		Queue<String> queue = Queue.create("it-retry-succeeded",
				String.class, QueueTestSupport.settings().isWorker(false).build());
		try {
			Job<String> job = queue.createJob("done-then-retried").save();
			String id = job.getId();
			// The state a successful run leaves: id in `succeeded`, out of `waiting`.
			queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).remove(id);
			queue.client().getSet(queue.keys().succeeded(), StringCodec.INSTANCE).add(id);

			queue.retryJob(id);
			queue.removeJob(id);

			assertThat(queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).isEmpty()).as("retry() left the id in `succeeded`, so removeJob skipped `lrem waiting` and "
							+ "deleted the job data — leaving a phantom in waiting").isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * A2: a handler that ignores interruption keeps running after its timeout fired, concurrently
	 * with the retry. Java cannot kill it, so the requirement is that the overlap is *reported*
	 * rather than silent.
	 */
	@Test
	void timedOutHandlerThatIgnoresInterruptIsReported() {
		Queue<String> queue = Queue.create("it-timeout-orphan",
				String.class, QueueTestSupport.settings().build());
		try {
			AtomicBoolean handlerRanToCompletion = new AtomicBoolean(false);
			CountDownLatch failed = new CountDownLatch(1);
			List<Throwable> errors = new CopyOnWriteArrayList<>();

			queue.addListener(new QueueListener<>() {
				@Override
				public void onFailed(Job<String> job, Throwable error) {
					failed.countDown();
				}

				@Override
				public void onError(Throwable error) {
					errors.add(error);
				}
			});

			queue.process(job -> {
				long deadline = System.currentTimeMillis() + 1500;
				while (System.currentTimeMillis() < deadline) {
					try {
						Thread.sleep(50);
					} catch (InterruptedException ignored) {
						// deliberately uncooperative with cancellation
					}
				}
				handlerRanToCompletion.set(true);
				return "late";
			});
			queue.createJob("slow").timeout(300).save();

			awaitUntil(Duration.ofSeconds(15), () -> failed.getCount() == 0);

			// The abandoned handler is still running at this point — that part is unavoidable.
			// What must not happen is it being invisible.
			assertThat(errors.stream().anyMatch(e -> e.getMessage() != null
							&& e.getMessage().contains("still running"))).isTrue();

			awaitUntil(Duration.ofSeconds(10), handlerRanToCompletion::get);
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
