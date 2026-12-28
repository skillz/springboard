package com.springboard.redis.queue;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import lombok.Data;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration for the job-queue feature, bound from {@code springboard.redis.queue.*}. Each
 * field maps to a {@link QueueSettings} knob; {@link QueueFactory} applies them (together with
 * the application's {@code RedissonClient}) to every queue it creates.
 *
 * <p>{@code @Validated} matters more here than it looks: {@link QueueFactory} builds a
 * {@link QueueSettings} lazily, inside {@code computeIfAbsent} on a queue's first use, so without
 * binding-time validation a bad value boots a healthy, ready pod and then throws on the first
 * {@code queue(...)} call — and keeps throwing, because a failed mapping function caches nothing.
 * These constraints move that failure to context startup where it belongs.
 *
 * <p>Every {@link Duration} carries {@code @DurationMin(millis = 1)}, not just {@code @NotNull}.
 * Zero is not a harmless "no delay" here — it is a spin. At {@code initialRedisFailureRetryDelay =
 * 0} both retry paths busy-loop against a Redis that is already failing, and at {@code stallInterval
 * = 0} the stall check runs every millisecond and fails every time, because the value is also the
 * {@code PX} argument of {@code checkStalledJobs} and Redis rejects a zero expiry. A 1ms floor is
 * enough: every backoff doubles from it and reaches its cap in a bounded number of failures.
 *
 * <p>{@code @DurationMin} is Hibernate Validator's — {@code jakarta.validation} has no bound for
 * {@link Duration}, and {@code @Min} does not apply to it. It arrives with
 * {@code spring-boot-starter-validation}, the same dependency {@code @Validated} already needs.
 */
@Data
@Validated
@ConfigurationProperties(prefix = "springboard.redis.queue")
public class QueueConfig {

	/** Master switch for the feature's auto-configuration. */
	private boolean enabled = true;

	/** Default worker concurrency for {@code queue.process(handler)} / {@code newWorker()}. */
	@Min(1)
	private int defaultConcurrency = 1;

	@NotNull
	@DurationMin(millis = 1)
	private Duration stallInterval = Duration.ofSeconds(5);
	@NotNull
	@DurationMin(millis = 1)
	private Duration nearTermWindow = Duration.ofMinutes(20);
	@NotNull
	@DurationMin(millis = 1)
	private Duration delayedDebounce = Duration.ofSeconds(1);
	@NotNull
	@DurationMin(millis = 1)
	private Duration pollTimeout = Duration.ofSeconds(1);
	@NotNull
	@DurationMin(millis = 1)
	private Duration initialRedisFailureRetryDelay = Duration.ofSeconds(1);
	@NotNull
	@DurationMin(millis = 1)
	private Duration closeTimeout = Duration.ofSeconds(5);

	private boolean getEvents = true;
	private boolean sendEvents = true;
	private boolean storeJobs = false;
	private boolean activateDelayedJobs = true;
	private boolean removeOnSuccess = true;
	private boolean removeOnFailure = false;

	@Min(1)
	private int redisScanCount = 100;
	@Min(1)
	private int maxDelayedRaisePerRun = 10_000;
	@Min(1)
	private int eventDispatchQueueCapacity = 10_000;
	@Min(1)
	private int saveAllChunkSize = 2_000;
	@Min(1)
	private int maxInFlightAsyncSaves = 1_000;
}
