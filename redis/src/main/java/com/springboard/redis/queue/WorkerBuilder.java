package com.springboard.redis.queue;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Fluent worker configuration: set the concurrency, the handler, and optional outcome callbacks,
 * then {@link #start()}. Obtain one via {@link Queue#newWorker()}. This is a thin convenience over
 * {@link Queue#process} and {@link Queue#addListener} — it self-documents the concurrency and lets
 * you attach a few common callbacks without declaring a full {@link QueueListener}.
 */
public final class WorkerBuilder<T> {

	private final Queue<T> queue;
	private int concurrency;
	private JobHandler<T, ?> handler;
	private BiConsumer<Job<T>, Object> succeededCb;
	private BiConsumer<Job<T>, Throwable> failedCb;
	private Consumer<Throwable> errorCb;

	public WorkerBuilder(Queue<T> queue) {
		this.queue = queue;
		this.concurrency = queue.settings().getConcurrency();
	}

	public WorkerBuilder<T> concurrency(int concurrency) {
		this.concurrency = concurrency;
		return this;
	}

	public <R> WorkerBuilder<T> handler(JobHandler<T, R> handler) {
		this.handler = handler;
		return this;
	}

	public WorkerBuilder<T> onSucceeded(BiConsumer<Job<T>, Object> callback) {
		this.succeededCb = callback;
		return this;
	}

	public WorkerBuilder<T> onFailed(BiConsumer<Job<T>, Throwable> callback) {
		this.failedCb = callback;
		return this;
	}

	public WorkerBuilder<T> onError(Consumer<Throwable> callback) {
		this.errorCb = callback;
		return this;
	}

	/** Register any callbacks, begin processing, and return the underlying queue. */
	public Queue<T> start() {
		if (handler == null) {
			throw new IllegalStateException("a handler is required");
		}
		if (succeededCb != null || failedCb != null || errorCb != null) {
			queue.addListener(new QueueListener<T>() {
				@Override
				public void onSucceeded(Job<T> job, Object result) {
					if (succeededCb != null) {
						succeededCb.accept(job, result);
					}
				}

				@Override
				public void onFailed(Job<T> job, Throwable error) {
					if (failedCb != null) {
						failedCb.accept(job, error);
					}
				}

				@Override
				public void onError(Throwable error) {
					if (errorCb != null) {
						errorCb.accept(error);
					}
				}
			});
		}
		queue.process(concurrency, handler);
		return queue;
	}
}
