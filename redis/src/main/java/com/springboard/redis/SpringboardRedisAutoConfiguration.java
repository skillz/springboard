package com.springboard.redis;

import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import com.springboard.redis.cache.RedisClient;
import com.springboard.redis.lock.DistributedLockClient;
import com.springboard.redis.messaging.pubsub.RedisPubSubClient;
import com.springboard.redis.messaging.stream.RedisStreamClient;

/**
 * {@link RedisClient}, {@link DistributedLockClient}, {@link RedisPubSubClient} and
 * {@link RedisStreamClient} on the service's own {@link RedissonClient} bean (built with
 * {@code RedissonClientBuilder}). Without that bean nothing here is created. Each client runs on
 * the endpoint {@link RedissonClients} picks for its {@link RedisArea}.
 */
@AutoConfiguration
@ConditionalOnBean(RedissonClient.class)
public class SpringboardRedisAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public RedisClient redisClient(ListableBeanFactory beanFactory) {
		return new RedisClient(new RedissonClients(beanFactory).forArea(RedisArea.CACHE));
	}

	@Bean
	@ConditionalOnMissingBean
	public DistributedLockClient distributedLockClient(ListableBeanFactory beanFactory) {
		return new DistributedLockClient(new RedissonClients(beanFactory).forArea(RedisArea.LOCK));
	}

	@Bean
	@ConditionalOnMissingBean
	public RedisPubSubClient redisPubSubClient(ListableBeanFactory beanFactory) {
		return new RedisPubSubClient(new RedissonClients(beanFactory).forArea(RedisArea.MESSAGING));
	}

	@Bean
	@ConditionalOnMissingBean
	public RedisStreamClient redisStreamClient(ListableBeanFactory beanFactory) {
		return new RedisStreamClient(new RedissonClients(beanFactory).forArea(RedisArea.MESSAGING));
	}
}
