package com.springboard.redis.messaging.pubsub;

import java.util.concurrent.atomic.AtomicInteger;

import org.redisson.api.RTopic;

import lombok.extern.slf4j.Slf4j;

/**
 * Detaches one pub/sub listener. Returned by {@code RedisPubSubClient}'s subscribe methods.
 *
 * <p>The {@code RedissonClient} is a shared singleton, so a listener stays registered until removed.
 * A component that subscribes on start and is re-created would otherwise stack a second listener and
 * process every message twice. {@link #close()} is idempotent, thread-safe and safe in teardown paths.
 */
@Slf4j
public final class RedisPubSubSubscription implements AutoCloseable {

	private static final int DETACHED = -1;

	private final RTopic topic;
	private final String channel;
	private final AtomicInteger listenerId;
	private final Runnable afterDetach;

	RedisPubSubSubscription(RTopic topic, int listenerId, Runnable afterDetach) {
		this.topic = topic;
		this.listenerId = new AtomicInteger(listenerId);
		this.afterDetach = afterDetach;
		this.channel = String.join(",", topic.getChannelNames());
	}

	/** Detaches the listener and stops its handler thread; messages not yet handled are dropped. Does nothing if already detached. */
	@Override
	public void close() {
		int id = listenerId.getAndSet(DETACHED);
		if (id == DETACHED) {
			return;
		}
		try {
			topic.removeListener(id);
		} catch (RuntimeException e) {
			log.warn("failed to remove listener on channel {}: {}", channel, e.getMessage());
		} finally {
			afterDetach.run();
		}
	}
}
