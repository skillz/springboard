package com.springboard.redis.queue;

import java.util.List;

/**
 * Typed queue events. Split into <b>local</b> callbacks
 * (fired by the instance that processed the job) and <b>remote</b> {@code onJob*} callbacks (fired
 * from the {@code events} pub/sub channel for any worker, when {@code getEvents} is enabled).
 * All methods default to no-ops; override what you need.
 */
public interface QueueListener<T> {

	// --- local ---
	default void onReady() { }

	default void onError(Throwable error) { }

	default void onSucceeded(Job<T> job, Object result) { }

	default void onRetrying(Job<T> job, Throwable error) { }

	default void onFailed(Job<T> job, Throwable error) { }

	/** Final failure (no retries left) — distinct from the retryable {@code failed} event. */
	default void onFailedFatal(Job<T> job, Throwable error) { }

	/**
	 * Jobs reclaimed by one stalled-job check, delivered as a batch. A callback per id would let
	 * a mass reclaim flood the event dispatcher and evict every other pending callback.
	 */
	default void onStalled(List<String> jobIds) { }

	default void onRaisedJobs(int count) { }

	// --- remote (pub/sub) ---
	default void onJobSucceeded(String jobId, Object result) { }

	default void onJobFailed(String jobId, String error) { }

	default void onJobRetrying(String jobId, String error) { }

	default void onJobProgress(String jobId, Object progress) { }
}
