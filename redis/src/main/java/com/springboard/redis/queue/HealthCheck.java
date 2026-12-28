package com.springboard.redis.queue;

/** Snapshot of queue sizes returned by {@link Queue#checkHealth()}. */
public record HealthCheck(
		long waiting,
		long active,
		long succeeded,
		long failed,
		long delayed,
		long newestJob) {
}
