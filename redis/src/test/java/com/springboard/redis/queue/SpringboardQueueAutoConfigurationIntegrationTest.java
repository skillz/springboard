package com.springboard.redis.queue;

import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Verifies the auto-configuration: it exposes a {@link QueueFactory} when a {@link RedissonClient}
 * bean is present (and backs off when it isn't), and that a factory-vended queue processes end-to-end.
 * Runs against Redis in Docker ({@code TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
class SpringboardQueueAutoConfigurationIntegrationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(SpringboardQueueAutoConfiguration.class));

	@Test
	void exposesFactoryAndProcessesAJob() {
		runner.withUserConfiguration(RedisConfig.class).run(context -> {
			assertThat(context).hasSingleBean(QueueFactory.class);

			QueueFactory factory = context.getBean(QueueFactory.class);
			Queue<String> queue = factory.queue("sbtq-autoconf", String.class);
			CountDownLatch done = new CountDownLatch(1);
			queue.addListener(new QueueListener<>() {
				@Override
				public void onSucceeded(Job<String> job, Object value) {
					done.countDown();
				}
			});
			queue.process(job -> "ok");
			queue.createJob("x").save();

			try {
				awaitUntil(Duration.ofSeconds(15), () -> done.getCount() == 0);
			} finally {
				queue.destroy();
			}
		});
	}

	@Test
	void backsOffWhenNoRedissonClient() {
		runner.run(context -> assertThat(context).doesNotHaveBean(QueueFactory.class));
	}

	@Configuration
	static class RedisConfig {
		@Bean(destroyMethod = "shutdown")
		RedissonClient redissonClient() {
			return QueueTestSupport.client();
		}
	}
}
