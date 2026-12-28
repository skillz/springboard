package com.springboard.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.springboard.redis.cache.RedisClient;
import com.springboard.redis.lock.DistributedLockClient;
import com.springboard.redis.messaging.pubsub.RedisPubSubClient;
import com.springboard.redis.messaging.stream.RedisStreamClient;

class SpringboardRedisAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(SpringboardRedisAutoConfiguration.class));

	@Test
	void withoutARedissonClient_nothingIsCreated() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(RedisClient.class);
			assertThat(context).doesNotHaveBean(DistributedLockClient.class);
			assertThat(context).doesNotHaveBean(RedisPubSubClient.class);
			assertThat(context).doesNotHaveBean(RedisStreamClient.class);
		});
	}

	@Test
	void theServicesRedissonClient_backsEveryClient() {
		runner.withBean(RedissonClient.class, () -> mock(RedissonClient.class)).run(context -> {
			assertThat(context).hasSingleBean(RedisClient.class);
			assertThat(context).hasSingleBean(DistributedLockClient.class);
			assertThat(context).hasSingleBean(RedisPubSubClient.class);
			assertThat(context).hasSingleBean(RedisStreamClient.class);
		});
	}

	@Test
	void serviceBeans_win() {
		RedissonClient redisson = mock(RedissonClient.class);
		RedisClient own = new RedisClient(redisson);
		runner.withBean(RedissonClient.class, () -> redisson)
				.withBean(RedisClient.class, () -> own)
				.run(context -> assertThat(context.getBean(RedisClient.class)).isSameAs(own));
	}
}
