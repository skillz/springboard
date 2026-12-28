package com.springboard.redis.messaging.pubsub;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import lombok.extern.slf4j.Slf4j;

/**
 * Hands one subscription's messages from Redisson's listener thread to a virtual thread of its own,
 * through a bounded backlog, so a slow handler neither holds up Redisson's shared listener threads
 * (which also deliver other channels, lock releases and queue events) nor grows the heap without
 * limit. Messages run in arrival order. When the backlog is full a message is dropped and counted,
 * with a WARN at most every 10 s: pub/sub is lossy anyway, and a drop is better than an
 * {@code OutOfMemoryError}.
 */
@Slf4j
final class MessageDispatcher {

	static final int DEFAULT_CAPACITY = 10_000;

	private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);

	private final String channel;
	private final Consumer<String> handler;
	private final BlockingQueue<String> backlog;
	private final AtomicLong dropped = new AtomicLong();
	private final AtomicLong lastWarnAt = new AtomicLong(System.nanoTime() - WARN_INTERVAL_NANOS);
	private final Thread drainer;

	private volatile boolean closed;

	MessageDispatcher(String channel, int capacity, Consumer<String> handler) {
		this.channel = channel;
		this.handler = handler;
		this.backlog = new ArrayBlockingQueue<>(capacity);
		this.drainer = Thread.ofVirtual().name("redis-pubsub-" + channel).start(this::drain);
	}

	/** Called on Redisson's listener thread: only enqueues. */
	void offer(String message) {
		if (closed || backlog.offer(message)) {
			return;
		}
		long total = dropped.incrementAndGet();
		long now = System.nanoTime();
		long last = lastWarnAt.get();
		if (now - last >= WARN_INTERVAL_NANOS && lastWarnAt.compareAndSet(last, now)) {
			log.warn("pub/sub backlog full on channel {}: {} messages dropped so far (capacity {}); the handler is slower than the publish rate",
					channel, total, backlog.remainingCapacity() + backlog.size());
		}
	}

	long dropped() {
		return dropped.get();
	}

	/** Stops the drainer; messages still in the backlog are dropped. */
	void close() {
		closed = true;
		drainer.interrupt();
	}

	private void drain() {
		while (!closed) {
			String message;
			try {
				message = backlog.take();
			} catch (InterruptedException e) {
				return;
			}
			handler.accept(message);
		}
	}
}
