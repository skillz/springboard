package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * A malformed {@code queue.*} value must stop the context, not the first job.
 *
 * <p>{@link QueueFactory} builds its {@link QueueSettings} lazily — inside
 * {@code computeIfAbsent}, on a queue's first use — so before {@code @Validated} these values were
 * only checked when application code first asked for a queue. A bad one booted a healthy, ready pod
 * and then threw deep inside a request or a scheduled job, and kept throwing, because a mapping
 * function that throws caches nothing.
 *
 * <p>Needs no Redis: the client is a mock, so this runs even where Docker is absent. That is the
 * point — it guards a startup contract, and one verified only where Docker runs is not verified.
 */
class QueueConfigValidationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(SpringboardQueueAutoConfiguration.class))
			.withBean(RedissonClient.class, () -> mock(RedissonClient.class));

	@Test
	void startsCleanlyWithDefaults() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).hasSingleBean(QueueFactory.class);
		});
	}

	@Test
	void rejectsNonPositiveConcurrencyAtStartup() {
		runner.withPropertyValues("springboard.redis.queue.default-concurrency=0")
				.run(context -> {
					assertThat(context).hasFailed();
					// The offending field name is on the BindValidationException down the cause
					// chain, not on the top-level UnsatisfiedDependencyException message — assert
					// across the whole chain so the test proves *which* property was rejected.
					assertThat(context.getStartupFailure())
							.hasStackTraceContaining("defaultConcurrency");
				});
	}

	@Test
	void rejectsNonPositiveBoundsAtStartup() {
		for (String property : new String[] {
				"springboard.redis.queue.max-delayed-raise-per-run=0",
				"springboard.redis.queue.event-dispatch-queue-capacity=0",
				"springboard.redis.queue.save-all-chunk-size=0",
				"springboard.redis.queue.max-in-flight-async-saves=0",
				"springboard.redis.queue.redis-scan-count=0",
		}) {
			runner.withPropertyValues(property)
					.run(context -> assertThat(context)
							.as("expected %s to fail the context", property)
							.hasFailed());
		}
	}

	/**
	 * Zero is the value that matters here, not just null. A Duration knob at {@code 0s} reads as
	 * "no delay" and is really a spin: {@code initial-redis-failure-retry-delay=0s} busy-loops both
	 * retry paths against a Redis that is already failing, and {@code stall-interval=0s} runs the
	 * stall check every millisecond while Redis rejects every one of them, because that value is
	 * also {@code checkStalledJobs}' {@code PX} argument. Before {@code @DurationMin} both bound
	 * cleanly and the pod came up healthy.
	 */
	@Test
	void rejectsZeroDurationsAtStartup() {
		for (String property : new String[] {
				"springboard.redis.queue.stall-interval=0s",
				"springboard.redis.queue.near-term-window=0s",
				"springboard.redis.queue.delayed-debounce=0s",
				"springboard.redis.queue.poll-timeout=0s",
				"springboard.redis.queue.initial-redis-failure-retry-delay=0s",
				"springboard.redis.queue.close-timeout=0s",
		}) {
			runner.withPropertyValues(property)
					.run(context -> assertThat(context)
							.as("expected %s to fail the context", property)
							.hasFailed());
		}
	}

	@Test
	void rejectsNegativeDurationsAtStartup() {
		runner.withPropertyValues("springboard.redis.queue.initial-redis-failure-retry-delay=-1s")
				.run(context -> {
					assertThat(context).hasFailed();
					assertThat(context.getStartupFailure())
							.hasStackTraceContaining("initialRedisFailureRetryDelay");
				});
	}

	/** The floor is 1ms, not something larger -- a legal small value must still start. */
	@Test
	void acceptsAOneMillisecondDuration() {
		runner.withPropertyValues("springboard.redis.queue.initial-redis-failure-retry-delay=1ms")
				.run(context -> assertThat(context).hasNotFailed());
	}
}
