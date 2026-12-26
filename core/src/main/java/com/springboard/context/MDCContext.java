package com.springboard.context;

import java.util.Map;
import java.util.concurrent.Callable;

import org.apache.commons.collections4.MapUtils;
import org.slf4j.MDC;

import lombok.extern.slf4j.Slf4j;

/**
 * Carries the caller thread's MDC onto whichever thread runs a task. The snapshot is taken
 * when {@code wrap} is called, so call it on the caller thread; the running thread gets
 * exactly that snapshot (or an empty MDC if the caller had none) and is cleared afterwards,
 * so nothing leaks onto a reused thread.
 */
@Slf4j
public final class MDCContext {

	private final Map<String, String> snapshot;

	private MDCContext(Map<String, String> snapshot) {
		this.snapshot = snapshot;
	}

	/**
	 * Wraps a fire-and-forget task. An exception is logged rather than rethrown: nothing
	 * awaits this task, and an exception left to the thread's default handler bypasses Log4j.
	 */
	public static Runnable wrap(Runnable delegate) {
		MDCContext context = new MDCContext(MDC.getCopyOfContextMap());
		return () -> context.run(delegate);
	}

	/** Wraps a task whose result or exception the caller collects, e.g. through a {@code Future}. */
	public static <T> Callable<T> wrap(Callable<T> delegate) {
		MDCContext context = new MDCContext(MDC.getCopyOfContextMap());
		return () -> context.call(delegate);
	}

	private void run(Runnable delegate) {
		try {
			restore();
			delegate.run();
		} catch (Exception e) {
			log.error("Error executing async task", e);
		} finally {
			MDC.clear();
		}
	}

	private <T> T call(Callable<T> delegate) throws Exception {
		try {
			restore();
			return delegate.call();
		} finally {
			MDC.clear();
		}
	}

	private void restore() {
		if (MapUtils.isNotEmpty(snapshot)) {
			MDC.setContextMap(snapshot);
		} else {
			MDC.clear();
		}
	}
}
