package com.springboard.redis.queue;

import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import com.springboard.context.CustomHeaders;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A job must be traceable back to whatever enqueued it. The producer's {@code X-Req-Id} is captured
 * at {@code save()} and restored into MDC while the handler runs, so a job executed long after the
 * request that scheduled it still logs under that request's id.
 *
 * <p>Runs against Redis in Docker ({@code TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
class CorrelationIdIntegrationTest {

	private static final String REQUEST_ID_KEY = CustomHeaders.REQUEST_ID_HEADER.getKey();

	private QueueSettings.Builder settings() {
		return QueueTestSupport.settings();
	}

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void theHandlerRunsUnderTheProducersRequestId() {
		Queue<String> queue = Queue.create("it-reqid", String.class, settings().build());
		try {
			AtomicReference<String> seen = new AtomicReference<>();
			queue.process(job -> {
				seen.set(MDC.get(REQUEST_ID_KEY));
				return null;
			});

			MDC.put(REQUEST_ID_KEY, "req-from-the-producer");
			queue.createJob("x").save();
			MDC.clear();   // the producer's request ends here; the worker must not depend on it

			awaitUntil(Duration.ofSeconds(15), () -> seen.get() != null);
			assertThat(seen.get()).isEqualTo("req-from-the-producer");
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void aJobSavedWithNoRequestIdStillGetsOneAtExecution() {
		Queue<String> queue = Queue.create("it-reqid-minted", String.class, settings().build());
		try {
			AtomicReference<String> seen = new AtomicReference<>();
			queue.process(job -> {
				seen.set(MDC.get(REQUEST_ID_KEY));
				return null;
			});

			MDC.clear();
			queue.createJob("x").save();

			awaitUntil(Duration.ofSeconds(15), () -> seen.get() != null);
			// Minted rather than inherited: the point is that no queue log line lands with an
			// empty correlation slot, which is the gap MdcSchedulingTaskDecorator closes for
			// @Scheduled work.
			assertThat(seen.get()).isNotBlank();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void theRequestIdSurvivesAnAsyncSave() {
		Queue<String> queue = Queue.create("it-reqid-async", String.class, settings().build());
		try {
			AtomicReference<String> seen = new AtomicReference<>();
			queue.process(job -> {
				seen.set(MDC.get(REQUEST_ID_KEY));
				return null;
			});

			MDC.put(REQUEST_ID_KEY, "req-from-async-save");
			// saveAsync hands the save to another thread. MDC is thread-local, so the id has to be
			// captured on THIS thread before the handoff -- otherwise async producers silently
			// enqueue jobs with no correlation id while sync ones work fine.
			queue.createJob("x").saveAsync().join();
			MDC.clear();

			awaitUntil(Duration.ofSeconds(15), () -> seen.get() != null);
			assertThat(seen.get()).isEqualTo("req-from-async-save");
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	@Test
	void theRequestIdSurvivesTheTimeoutPathOntoAnotherThread() {
		Queue<String> queue = Queue.create("it-reqid-timeout", String.class, settings().build());
		try {
			AtomicReference<String> seen = new AtomicReference<>();
			queue.process(job -> {
				seen.set(MDC.get(REQUEST_ID_KEY));
				return null;
			});

			MDC.put(REQUEST_ID_KEY, "req-across-threads");
			// A per-job timeout moves the handler onto asyncExecutor, so the id has to be
			// propagated explicitly rather than inherited from the worker thread.
			queue.createJob("x").timeout(Duration.ofSeconds(10)).save();
			MDC.clear();

			awaitUntil(Duration.ofSeconds(15), () -> seen.get() != null);
			assertThat(seen.get()).isEqualTo("req-across-threads");
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
