package com.springboard.redis.queue;


/**
 * Computes the delay (ms) before a failed job is retried. Implementations may read and mutate
 * the job's backoff options (e.g. {@code exponential}
 * doubles the stored delay each call); the mutated options are persisted with the job on each retry.
 */
@FunctionalInterface
public interface BackoffStrategy {
	long nextDelayMillis(Job<?> job);
}
