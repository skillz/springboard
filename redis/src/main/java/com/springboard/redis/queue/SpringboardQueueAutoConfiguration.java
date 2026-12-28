package com.springboard.redis.queue;

import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import com.springboard.redis.RedisArea;
import com.springboard.redis.RedissonClients;

/**
 * Auto-configures the job-queue feature when the application supplies a {@link RedissonClient}
 * bean (the springboard convention — services declare their own client). Exposes a
 * {@link QueueFactory} for producing and consuming jobs, on the client {@link RedissonClients} picks
 * for {@link RedisArea#QUEUE}. Disable with
 * {@code springboard.redis.queue.enabled=false}.
 */
@AutoConfiguration
@ConditionalOnBean(RedissonClient.class)
@ConditionalOnProperty(prefix = "springboard.redis.queue", name = "enabled",
		havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(QueueConfig.class)
public class SpringboardQueueAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public QueueFactory queueFactory(ListableBeanFactory beanFactory, QueueConfig properties) {
		return new QueueFactory(new RedissonClients(beanFactory).forArea(RedisArea.QUEUE), properties);
	}
}
