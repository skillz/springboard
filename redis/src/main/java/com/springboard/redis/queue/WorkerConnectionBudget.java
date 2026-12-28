package com.springboard.redis.queue;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

/**
 * Tracks how many blocking fetchers every queue worker runs on each {@link RedissonClient}, and says
 * when they would take most of its connection pool. Each fetcher holds a pooled connection for the
 * whole of its {@code BRPOPLPUSH} ({@code poll-timeout}), idle or not, so at the pool size every other
 * command on the client (cache reads, locks, the queue's own {@code finishJob}) waits up to a second
 * for a connection, without an error or a log line. Several queues on one client add up, which is
 * why the total is kept per client and not per queue.
 */
final class WorkerConnectionBudget {

	/** One per JVM: queues built on the same client have to share the count. */
	static final WorkerConnectionBudget SHARED = new WorkerConnectionBudget();

	/** Connections left free for everything else: a quarter of the pool, and never fewer than this. */
	static final int MIN_HEADROOM = 8;

	// Weak keys, so a client that's been shut down and dropped doesn't stay counted.
	private final Map<RedissonClient, AtomicInteger> fetchersByClient = Collections.synchronizedMap(new WeakHashMap<>());

	/**
	 * Counts {@code concurrency} more fetchers on {@code client} and returns a warning if the total
	 * leaves less than the headroom free, or empty when it fits or the pool size can't be read.
	 */
	Optional<String> reserve(RedissonClient client, int concurrency) {
		int total = fetchersByClient.computeIfAbsent(client, c -> new AtomicInteger()).addAndGet(concurrency);
		OptionalInt poolSize = poolSize(client);
		if (poolSize.isEmpty()) {
			return Optional.empty();
		}
		int pool = poolSize.getAsInt();
		int headroom = Math.max(MIN_HEADROOM, pool / 4);
		if (total <= pool - headroom) {
			return Optional.empty();
		}
		return Optional.of(("queue workers on this Redis client now run %d blocking fetchers against a pool of %d "
				+ "connections, leaving %d for every other command (keep at least %d free). Each idle fetcher holds "
				+ "a connection for poll-timeout, so cache, lock and queue calls on this client will wait for one. "
				+ "Raise connection-pool-size above %d, lower worker concurrency, or give the queue its own client "
				+ "(queue.redis).").formatted(total, pool, Math.max(0, pool - total), headroom, total + headroom));
	}

	/** Gives back what {@link #reserve} counted, when the worker stops. */
	void release(RedissonClient client, int concurrency) {
		AtomicInteger count = fetchersByClient.get(client);
		if (count != null) {
			count.addAndGet(-concurrency);
		}
	}

	int fetchers(RedissonClient client) {
		AtomicInteger count = fetchersByClient.get(client);
		return count == null ? 0 : count.get();
	}

	/** The pool commands are sent on: the single server's, or the master pool for cluster and sentinel. */
	private OptionalInt poolSize(RedissonClient client) {
		Config config = client.getConfig();
		if (config == null) {
			return OptionalInt.empty();
		}
		if (config.isSingleConfig()) {
			return OptionalInt.of(config.useSingleServer().getConnectionPoolSize());
		}
		if (config.isClusterConfig()) {
			return OptionalInt.of(config.useClusterServers().getMasterConnectionPoolSize());
		}
		if (config.isSentinelConfig()) {
			return OptionalInt.of(config.useSentinelServers().getMasterConnectionPoolSize());
		}
		return OptionalInt.empty();
	}
}
