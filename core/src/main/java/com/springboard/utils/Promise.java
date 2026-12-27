package com.springboard.utils;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.springboard.context.MDCContext;

/** Virtual-thread fan-out with MDC propagation. */
public final class Promise {

	private static final String THREAD_NAME = "virtual-thread";
	/** Far enough ahead to never pass, close enough that {@code nanoTime() + it} can't overflow. */
	private static final Duration NO_DEADLINE = Duration.ofDays(365L * 100);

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
	 * the results in input order.
	 *
	 * <p>Fails fast: the first task to fail ends the call at once, and the other tasks are
	 * interrupted (not awaited). A {@code RuntimeException} or {@code Error} from a task is rethrown
	 * as is, so a {@code SpringboardException} keeps its HTTP status; a checked exception is wrapped
	 * in a {@code RuntimeException}.
	 */
	public static List<?> all(List<Callable<?>> tasks) {
		return all(tasks, NO_DEADLINE);
	}

	/**
	 * {@link #all(List)} with a deadline for the whole call: if any task is still running when
	 * {@code timeout} has passed, the unfinished tasks are interrupted and a {@code RuntimeException}
	 * caused by a {@code TimeoutException} is thrown. Size it to the caller's own latency budget.
	 */
	public static List<?> all(List<Callable<?>> tasks, Duration timeout) {
		long deadline = System.nanoTime() + timeout.toNanos();
		ExecutorService executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(THREAD_NAME).factory());
		CompletionService<Object> completion = new ExecutorCompletionService<>(executor);
		// MDCContext.wrap must run here, on the caller thread, to capture the caller's MDC.
		List<Future<Object>> futures = tasks.stream()
				.map(task -> {
					Callable<?> wrapped = MDCContext.wrap(task);
					return completion.submit(wrapped::call);
				})
				.toList();
		try {
			for (int i = 0; i < futures.size(); i++) {
				Future<Object> done = completion.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
				if (done == null) {
					executor.shutdownNow();
					throw new RuntimeException("Promise.all() timed out after " + timeout, new TimeoutException());
				}
				done.get();
			}
		} catch (ExecutionException e) {
			executor.shutdownNow();
			Throwable cause = e.getCause();
			if (cause instanceof RuntimeException runtime) {
				throw runtime;
			}
			if (cause instanceof Error error) {
				throw error;
			}
			throw new RuntimeException("Promise.all() execution failed", cause);
		} catch (InterruptedException e) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
			throw new RuntimeException("Promise.all() execution interrupted", e);
		}
		executor.close();
		return futures.stream().map(Future::resultNow).toList();
	}
}
