package com.springboard.redis.queue;

import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import com.springboard.redis.TestRedis;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A graceful {@code close()} must not let another instance reclaim the jobs it is still draining.
 *
 * <p>Every other stall test in this suite is single-instance, which is precisely why this class
 * exists: the reclaim is performed by a <em>different</em> queue running {@code checkStalledJobs},
 * so a one-queue test cannot observe it no matter how the drain behaves.
 *
 * <p>The invariant: while queue A is draining, A keeps SREM-ing its in-flight ids out of
 * {@code stalling}, so B's check finds nothing to reclaim. Stop A's heartbeat when the drain starts
 * instead of when it ends and the job is reclaimed mid-flight — it then runs a second time on
 * another pod while A is still legitimately running it, on an ordinary rolling deploy.
 *
 * <p>Runs against Redis in Docker ({@link TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
class DrainHeartbeatIntegrationTest {

	/** Short so the reclaim window is seconds, not tens of seconds: check and heartbeat run at half this. */
	private static final Duration STALL_INTERVAL = Duration.ofSeconds(1);

	private QueueSettings.Builder settings() {
		return QueueTestSupport.settings().stallInterval(STALL_INTERVAL);
	}

	@Test
	void aJobStillDrainingIsNotReclaimedByAnotherInstance() throws InterruptedException {
		Queue<String> worker = Queue.create("it-drain-heartbeat", String.class, settings().build());
		Queue<String> observer = Queue.create("it-drain-heartbeat",
				String.class, settings().isWorker(false).build());

		CountDownLatch handlerStarted = new CountDownLatch(1);
		CountDownLatch releaseHandler = new CountDownLatch(1);
		AtomicInteger executions = new AtomicInteger();

		try {
			worker.process(job -> {
				executions.incrementAndGet();
				handlerStarted.countDown();
				// Hold the job well past two stall intervals, so the whole drain is spent with a
				// handler legitimately still running.
				releaseHandler.await(20, TimeUnit.SECONDS);
				return null;
			});
			worker.createJob("slow").save();
			assertThat(handlerStarted.await(15, TimeUnit.SECONDS))
					.as("handler should have started").isTrue();

			// Close on another thread: close() blocks for the whole drain, and the assertion has to
			// run *during* it.
			Thread closing = new Thread(() -> worker.close(Duration.ofSeconds(15)), "closing-queue");
			closing.setDaemon(true);
			closing.start();

			// While A drains, B runs the stall check. The script's stallBlock mutex rate-limits this
			// to roughly one effective check per stallInterval, so this window allows several.
			int reclaimed = 0;
			long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
			while (System.nanoTime() < deadline) {
				reclaimed += observer.checkStalledJobs();
				Thread.sleep(200);
			}

			assertThat(reclaimed)
					.as("a job still draining must not be reclaimed by another instance")
					.isZero();
			assertThat(executions.get())
					.as("the handler must not have been started a second time")
					.isEqualTo(1);

			releaseHandler.countDown();
			closing.join(TimeUnit.SECONDS.toMillis(20));
		} finally {
			releaseHandler.countDown();
			observer.destroy();
			observer.close();
			worker.close();
		}
	}

	/**
	 * The other half of the contract: once the drain is over, the heartbeat really is stopped, so a
	 * job left behind by a drain that timed out is still recoverable. Without this, "keep the
	 * heartbeat alive longer" could be implemented as "never stop it", which would strand jobs.
	 */
	@Test
	void afterCloseReturnsTheHeartbeatIsStoppedSoAbandonedJobsAreStillRecoverable()
			throws InterruptedException {
		Queue<String> worker = Queue.create("it-drain-heartbeat-timeout", String.class, settings().build());
		Queue<String> observer = Queue.create("it-drain-heartbeat-timeout",
				String.class, settings().isWorker(false).build());

		CountDownLatch handlerStarted = new CountDownLatch(1);
		CountDownLatch releaseHandler = new CountDownLatch(1);
		CountDownLatch handlerExited = new CountDownLatch(1);

		try {
			worker.process(job -> {
				handlerStarted.countDown();
				try {
					releaseHandler.await(30, TimeUnit.SECONDS);
				} finally {
					handlerExited.countDown();
				}
				return null;
			});
			worker.createJob("abandoned").save();
			assertThat(handlerStarted.await(15, TimeUnit.SECONDS)).isTrue();

			// Drain timeout far shorter than the handler: close() gives up and leaves it running.
			worker.close(Duration.ofMillis(500));

			// Now the job genuinely is abandoned as far as the cluster is concerned, so the observer
			// must be able to reclaim it.
			awaitUntil(Duration.ofSeconds(15), () -> {
				try {
					return observer.checkStalledJobs() > 0;
				} catch (RuntimeException e) {
					return false;
				}
			});
		} finally {
			// This test deliberately abandons a running handler. Wait for it to actually exit before
			// returning: leaving a live handler and its Redis connections behind leaks into whatever
			// test runs next on the shared client, which is exactly how this class first went red.
			releaseHandler.countDown();
			handlerExited.await(10, TimeUnit.SECONDS);
			observer.destroy();
			observer.close();
		}
	}
}
