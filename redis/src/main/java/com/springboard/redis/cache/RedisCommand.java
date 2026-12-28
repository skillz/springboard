package com.springboard.redis.cache;

import org.redisson.api.RBatch;

/** One command queued onto a batch; {@link RedisClient#execute} sends a list of them in one round-trip. */
@FunctionalInterface
public interface RedisCommand {

	void execute(RBatch batch);
}
