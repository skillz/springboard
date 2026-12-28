package com.springboard.redis;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * The parts of springboard-redis that can run on their own Redis endpoint. A service moves an area
 * by declaring a {@code RedissonClient} bean with the area's name; an area without one uses the
 * main client. Several areas share an endpoint through one bean with several names:
 * {@code @Bean(name = {"messagingRedissonClient", "queueRedissonClient"})}.
 */
@Getter
@RequiredArgsConstructor
public enum RedisArea {

	/** {@code RedisClient}. */
	CACHE("cacheRedissonClient"),
	/** {@code DistributedLockClient}. */
	LOCK("lockRedissonClient"),
	/** {@code RedisPubSubClient} and {@code RedisStreamClient}. */
	MESSAGING("messagingRedissonClient"),
	/** {@code QueueFactory}. */
	QUEUE("queueRedissonClient");

	private final String beanName;
}
