package com.springboard.redis.queue;

/**
 * Thrown by a public operation invoked after {@link Queue#close}. Distinguishes a deliberate
 * "queue is closed" rejection from whatever exception happens to surface from a shut-down client —
 * which, for an <b>injected</b> {@link org.redisson.api.RedissonClient}, is nothing at all: the
 * client keeps working, so without this guard the call would silently succeed against a queue
 * nobody is draining.
 */
public final class QueueClosedException extends IllegalStateException {

	public QueueClosedException(String message) {
		super(message);
	}
}
