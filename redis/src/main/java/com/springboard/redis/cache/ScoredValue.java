package com.springboard.redis.cache;

/** A sorted-set member with its score, as {@link RedisClient}'s score-returning reads give it. */
public record ScoredValue<T>(T value, double score) {
}
