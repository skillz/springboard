package com.springboard.redis.queue;

import org.redisson.api.RedissonClient;

/**
 * Holds the {@link RedissonClient} the queue runs on. The client is always supplied by the caller
 * (a Spring-managed bean) and its lifecycle is owned by the caller — the queue never shuts it down.
 */
final class RedissonSupport {

	private final RedissonClient client;

	private RedissonSupport(RedissonClient client) {
		this.client = client;
	}

	public static RedissonSupport from(QueueSettings settings) {
		RedissonClient client = settings.getRedissonClient();
		if (client == null) {
			throw new IllegalArgumentException("QueueSettings.redissonClient is required");
		}
		return new RedissonSupport(client);
	}

	public RedissonClient client() {
		return client;
	}

	public boolean ownsClient() {
		return false;
	}

	/** No-op: the client is a caller-owned (Spring-managed) bean and outlives the queue. */
	public void shutdownIfOwned() {
		// intentionally empty
	}
}
