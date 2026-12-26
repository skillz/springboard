package com.springboard.utils;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.springboard.context.MDCContext;

/** Virtual-thread fan-out with MDC propagation. */
public final class Promise {

	private static final String THREAD_NAME = "virtual-thread";

	private Promise() {
	}

	/** Runs the task on a new virtual thread, carrying the caller's MDC. */
	public static void runAsync(Runnable runnable) {
		runAsync(THREAD_NAME, runnable);
	}

	/** Runs the task on a new, named virtual thread, carrying the caller's MDC. */
	public static void runAsync(String threadName, Runnable runnable) {
		Thread.ofVirtual().name(threadName).start(MDCContext.wrap(runnable));
	}

	/**
	 * Runs every task in parallel on virtual threads, each with the caller's MDC, and returns
	 * the results in input order. The first failure is rethrown wrapped in a
	 * {@link RuntimeException}.
	 */
	public static List<?> all(List<Callable<?>> tasks) {
		try (ExecutorService executor = Executors.newThreadPerTaskExecutor(
				Thread.ofVirtual().name(THREAD_NAME).factory())) {
			// MDCContext.wrap must run here, on the caller thread, to capture the caller's MDC.
			List<? extends Future<?>> futures = tasks.stream()
					.map(task -> executor.submit(MDCContext.wrap(task)))
					.toList();
			return futures.stream().map(future -> {
				try {
					return future.get();
				} catch (ExecutionException e) {
					throw new RuntimeException("Promise.all() execution failed", e);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new RuntimeException("Promise.all() execution interrupted", e);
				}
			}).toList();
		}
	}
}
