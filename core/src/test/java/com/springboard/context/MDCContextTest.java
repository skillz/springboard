package com.springboard.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class MDCContextTest {

	private final ExecutorService executor = Executors.newSingleThreadExecutor();

	@AfterEach
	void tearDown() {
		MDC.clear();
		executor.shutdownNow();
	}

	@Test
	void runnable_seesCallerMdc_onAnotherThread() throws Exception {
		MDC.put("X-Req-Id", "req-1");
		AtomicReference<String> seen = new AtomicReference<>();

		executor.submit(MDCContext.wrap((Runnable) () -> seen.set(MDC.get("X-Req-Id")))).get();

		assertThat(seen.get()).isEqualTo("req-1");
	}

	@Test
	void snapshot_isTakenAtWrapTime_notRunTime() throws Exception {
		MDC.put("X-Req-Id", "at-wrap");
		Callable<String> task = MDCContext.wrap(() -> MDC.get("X-Req-Id"));
		MDC.put("X-Req-Id", "changed-later");

		assertThat(executor.submit(task).get()).isEqualTo("at-wrap");
	}

	@Test
	void runningThread_isClearedAfterTask() throws Exception {
		MDC.put("X-Req-Id", "req-1");
		executor.submit(MDCContext.wrap((Runnable) () -> { })).get();

		Map<String, String> afterwards = executor.submit(MDC::getCopyOfContextMap).get();

		assertThat(afterwards).isNullOrEmpty();
	}

	@Test
	void callerWithoutMdc_clearsStaleMdcOnReusedThread() throws Exception {
		executor.submit(() -> MDC.put("stale", "left-over")).get();

		Map<String, String> seen = executor.submit(MDCContext.wrap(MDC::getCopyOfContextMap)).get();

		assertThat(seen).isNullOrEmpty();
	}

	@Test
	void callable_exceptionReachesCaller() {
		Callable<Object> failing = MDCContext.wrap(() -> {
			throw new IllegalStateException("boom");
		});

		assertThatThrownBy(() -> executor.submit(failing).get())
				.isInstanceOf(ExecutionException.class)
				.hasRootCauseMessage("boom");
	}

	@Test
	void runnable_exceptionIsLoggedNotPropagated_andMdcCleared() throws Exception {
		MDC.put("X-Req-Id", "req-1");
		Runnable failing = MDCContext.wrap((Runnable) () -> {
			throw new IllegalStateException("boom");
		});

		executor.submit(failing).get();

		assertThat(executor.submit(MDC::getCopyOfContextMap).get()).isNullOrEmpty();
	}
}
