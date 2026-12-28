package com.springboard.redis.queue;


/**
 * Processes a single job of payload type {@code T} and returns a result of type {@code R} (which may
 * be {@code null}). Throwing marks the job failed (and eligible for retry per its backoff/retries).
 * This is the handler passed to {@code Queue#process}.
 */
@FunctionalInterface
public interface JobHandler<T, R> {
	R handle(Job<T> job) throws Exception;
}
