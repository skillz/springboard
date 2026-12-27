package com.springboard.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
	void all_runtimeFailure_isRethrownAsIs_soItsTypeAndStatusSurvive() {
		List<Callable<?>> tasks = List.of(() -> "ok", () -> {
			throw new IllegalStateException("boom");
		});

		assertThatThrownBy(() -> Promise.all(tasks))
				.isExactlyInstanceOf(IllegalStateException.class)
				.hasMessage("boom");
	}

	@Test
	void all_checkedFailure_isWrappedWithCause() {
		List<Callable<?>> tasks = List.of(() -> {
			throw new IOException("disk");
		});

		assertThatThrownBy(() -> Promise.all(tasks))
				.isExactlyInstanceOf(RuntimeException.class)
				.hasMessage("Promise.all() execution failed")
				.hasCauseInstanceOf(IOException.class);
	}

	@Test
	void all_failingTask_stillRunsWithCallerMdc_soItsLogLinesCarryTheRequestId() {
		MDC.put("X-Req-Id", "req-9");
		CompletableFuture<String> seenByFailingTask = new CompletableFuture<>();
		List<Callable<?>> tasks = List.of(() -> {
			seenByFailingTask.complete(MDC.get("X-Req-Id"));
			throw new IllegalStateException("boom");
		});

		assertThatThrownBy(() -> Promise.all(tasks)).hasMessage("boom");

		assertThat(seenByFailingTask).isCompletedWithValue("req-9");
		assertThat(MDC.get("X-Req-Id")).as("caller MDC untouched").isEqualTo("req-9");
	}

	@Test
	void all_firstFailure_failsFast_andInterruptsTheOtherTasks() throws Exception {
		CountDownLatch slowStarted = new CountDownLatch(1);
		CountDownLatch slowInterrupted = new CountDownLatch(1);
		List<Callable<?>> tasks = List.of(
				() -> {
					slowStarted.countDown();
					try {
						Thread.sleep(10_000);
					} catch (InterruptedException e) {
						slowInterrupted.countDown();
					}
					return "slow";
				},
				() -> {
					assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
					throw new IllegalStateException("boom");
				});

		long start = System.nanoTime();
		assertThatThrownBy(() -> Promise.all(tasks)).hasMessage("boom");

		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(2_000);
		assertThat(slowInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void all_callerInterrupted_cancelsTasks_andKeepsTheInterruptFlag() {
		List<Callable<?>> tasks = List.of(() -> {
			Thread.sleep(10_000);
			return "slow";
		});
		Thread.currentThread().interrupt();

		try {
			assertThatThrownBy(() -> Promise.all(tasks))
					.hasMessage("Promise.all() execution interrupted")
					.hasCauseInstanceOf(InterruptedException.class);
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void allWithTimeout_returnsResults_whenEveryTaskFinishesInTime() {
		List<Callable<?>> tasks = List.of(() -> "a", () -> "b");

		assertThat((List<Object>) Promise.all(tasks, Duration.ofSeconds(5))).containsExactly("a", "b");
	}

	@Test
	void allWithTimeout_failsAtTheDeadline_andInterruptsUnfinishedTasks() throws Exception {
		CountDownLatch slowInterrupted = new CountDownLatch(1);
		List<Callable<?>> tasks = List.of(() -> "fast", () -> {
			try {
				Thread.sleep(10_000);
			} catch (InterruptedException e) {
				slowInterrupted.countDown();
			}
			return "slow";
		});

		long start = System.nanoTime();
		assertThatThrownBy(() -> Promise.all(tasks, Duration.ofMillis(200)))
				.isExactlyInstanceOf(RuntimeException.class)
				.hasMessage("Promise.all() timed out after PT0.2S")
				.hasCauseInstanceOf(TimeoutException.class);

		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(150L, 2_000L);
		assertThat(slowInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void allWithTimeout_taskFailureBeforeTheDeadline_isRethrownAsIs() {
		List<Callable<?>> tasks = List.of(() -> {
			throw new IllegalStateException("boom");
		});

		assertThatThrownBy(() -> Promise.all(tasks, Duration.ofSeconds(5))).isExactlyInstanceOf(IllegalStateException.class);
	}
}
