package com.springboard.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

@SuppressWarnings("unchecked")
class PromiseTest {

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void runAsync_runsOnVirtualThread_withCallerMdc() throws Exception {
		MDC.put("X-Req-Id", "req-1");
		CompletableFuture<String> seen = new CompletableFuture<>();

		Promise.runAsync("worker", () -> seen.complete(
				Thread.currentThread().isVirtual() + ":" + Thread.currentThread().getName() + ":" + MDC.get("X-Req-Id")));

		assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo("true:worker:req-1");
	}

	@Test
	void all_returnsResultsInInputOrder_eachWithCallerMdc() {
		MDC.put("X-Req-Id", "req-1");
		List<Callable<?>> tasks = List.of(
				() -> {
					Thread.sleep(50);
					return "slow:" + MDC.get("X-Req-Id");
				},
				() -> "fast:" + MDC.get("X-Req-Id"));

		assertThat((List<Object>) Promise.all(tasks)).containsExactly("slow:req-1", "fast:req-1");
	}

	@Test
	void all_emptyList_returnsEmpty() {
		assertThat(Promise.all(List.of())).isEmpty();
	}

	@Test
	void all_failingTask_isRethrownWithCause() {
		List<Callable<?>> tasks = List.of(() -> "ok", () -> {
			throw new IllegalStateException("boom");
		});

		assertThatThrownBy(() -> Promise.all(tasks))
				.isInstanceOf(RuntimeException.class)
				.hasMessage("Promise.all() execution failed")
				.hasRootCauseMessage("boom");
	}
}
