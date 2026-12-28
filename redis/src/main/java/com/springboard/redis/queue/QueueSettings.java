package com.springboard.redis.queue;

import java.time.Duration;
import lombok.Builder;
import lombok.Getter;
import org.redisson.api.RedissonClient;

/**
 * Immutable queue configuration. Build via {@link #builder()}. Time-valued settings are
 * {@link Duration}s.
 *
 * <p>The queue runs on a caller-supplied {@link RedissonClient} (required) — a Spring-managed bean
 * whose lifecycle the caller owns; the queue never shuts it down.
 *
 * <p>Validation lives in the constructor rather than a hand-written {@code build()}, because that is
 * what Lombok's generated builder calls — so the invariants hold however an instance is created.
 */
@Getter
@lombok.Builder(builderClassName = "Builder")
public final class QueueSettings {

	@Builder.Default
	private final Duration stallInterval = Duration.ofMillis(5000);

	@Builder.Default
	private final Duration nearTermWindow = Duration.ofMillis(20L * 60 * 1000);

	@Builder.Default
	private final Duration delayedDebounce = Duration.ofMillis(1000);

	@Builder.Default
	private final boolean isWorker = true;

	/**
	 * If false, {@code connect()} must be called explicitly (or via {@code Queue#awaitReady}) before
	 * use. Lets callers control exactly when the blocking connect (script load + subscribe) happens.
	 */
	@Builder.Default
	private final boolean autoConnect = true;

	@Builder.Default
	private final boolean getEvents = true;

	@Builder.Default
	private final boolean sendEvents = true;

	/**
	 * Off by default: the local cache is only ever evicted when a job reaches a terminal state via
	 * the {@code events} channel, so a producer of long-delay timers (or any queue with
	 * {@code getEvents} disabled) retains every job it saves. It is also write-only on both hot
	 * paths — processing reads job data straight from Redis. Opt in when you hold {@link Job}
	 * instances and want their progress/retries kept fresh.
	 */
	@Builder.Default
	private final boolean storeJobs = false;

	@Builder.Default
	private final boolean ensureScripts = true;

	/**
	 * On by default, so delayed jobs and retry backoffs become due without anything else to set up.
	 * Every instance with it on runs a timer and holds one more pub/sub subscription; turn it off
	 * on instances that only produce, if another instance activates.
	 */
	@Builder.Default
	private final boolean activateDelayedJobs = true;

	/**
	 * On by default: a succeeded job is deleted from Redis. Off, every succeeded job stays in the
	 * {@code jobs} hash and the {@code succeeded} set until {@code removeJob} or {@code destroy},
	 * about 300 bytes per job with nothing that expires it.
	 */
	@Builder.Default
	private final boolean removeOnSuccess = true;

	@Builder.Default
	private final boolean removeOnFailure = false;

	@Builder.Default
	private final int redisScanCount = 100;

	/**
	 * Bounds one {@code raiseDelayedJobs} run so a mass-expiry burst cannot block Redis in a single
	 * atomic script. The activator immediately re-invokes while jobs are still due.
	 */
	@Builder.Default
	private final int maxDelayedRaisePerRun = 10_000;

	/**
	 * Bounds the listener-callback queue. Full means a listener cannot keep up, and further events
	 * are dropped and counted ({@code Queue#droppedEvents}) rather than growing until OOM.
	 */
	@Builder.Default
	private final int eventDispatchQueueCapacity = 10_000;

	/**
	 * Redisson buffers a batch's commands in client memory until {@code execute()}, so an un-chunked
	 * {@code saveAll} holds one serialized payload per job. Chunking keeps the pipelining win
	 * without the unbounded footprint.
	 */
	@Builder.Default
	private final int saveAllChunkSize = 2_000;

	/**
	 * Bounds concurrent {@code saveJobAsync} calls. Past this the caller blocks rather than spawning
	 * one virtual thread per job, each retaining a {@link Job} and its payload.
	 */
	@Builder.Default
	private final int maxInFlightAsyncSaves = 1_000;

	@Builder.Default
	private final Duration initialRedisFailureRetryDelay = Duration.ofMillis(1000);

	/** How long each fetcher's blocking pop waits before timing out and re-checking shutdown. */
	@Builder.Default
	private final Duration pollTimeout = Duration.ofSeconds(1);

	@Builder.Default
	private final int concurrency = 1;

	@Builder.Default
	private final Duration closeTimeout = Duration.ofMillis(5000);

	private final RedissonClient redissonClient;

	@SuppressWarnings("checkstyle:ParameterNumber")
	private QueueSettings(Duration stallInterval, Duration nearTermWindow, Duration delayedDebounce,
						  boolean isWorker, boolean autoConnect, boolean getEvents,
						  boolean sendEvents, boolean storeJobs, boolean ensureScripts,
						  boolean activateDelayedJobs, boolean removeOnSuccess,
						  boolean removeOnFailure, int redisScanCount, int maxDelayedRaisePerRun,
						  int eventDispatchQueueCapacity, int saveAllChunkSize,
						  int maxInFlightAsyncSaves, Duration initialRedisFailureRetryDelay,
						  Duration pollTimeout, int concurrency, Duration closeTimeout,
						  RedissonClient redissonClient) {
		if (concurrency < 1) {
			throw new IllegalArgumentException("concurrency must be >= 1");
		}
		if (maxDelayedRaisePerRun < 1) {
			throw new IllegalArgumentException("maxDelayedRaisePerRun must be >= 1");
		}
		if (eventDispatchQueueCapacity < 1) {
			throw new IllegalArgumentException("eventDispatchQueueCapacity must be >= 1");
		}
		if (saveAllChunkSize < 1) {
			throw new IllegalArgumentException("saveAllChunkSize must be >= 1");
		}
		if (maxInFlightAsyncSaves < 1) {
			throw new IllegalArgumentException("maxInFlightAsyncSaves must be >= 1");
		}
		if (redissonClient == null) {
			throw new IllegalArgumentException("redissonClient is required");
		}
		// Durations are checked here and not only in QueueConfig: the binder covers Spring
		// consumers, and this covers everyone who reaches the builder directly -- every unit test,
		// and any consumer wiring a queue without configuration properties. Zero is not "no delay",
		// it is a spin: at initialRedisFailureRetryDelay = 0 both retry paths busy-loop against a
		// Redis that is already failing, and at stallInterval = 0 the check runs every millisecond
		// and fails every time, because that value is also checkStalledJobs' PX argument and Redis
		// rejects a zero expiry.
		requirePositive(stallInterval, "stallInterval");
		requirePositive(nearTermWindow, "nearTermWindow");
		requirePositive(delayedDebounce, "delayedDebounce");
		requirePositive(initialRedisFailureRetryDelay, "initialRedisFailureRetryDelay");
		requirePositive(pollTimeout, "pollTimeout");
		requirePositive(closeTimeout, "closeTimeout");
		this.stallInterval = stallInterval;
		this.nearTermWindow = nearTermWindow;
		this.delayedDebounce = delayedDebounce;
		this.isWorker = isWorker;
		this.autoConnect = autoConnect;
		this.getEvents = getEvents;
		this.sendEvents = sendEvents;
		this.storeJobs = storeJobs;
		this.ensureScripts = ensureScripts;
		this.activateDelayedJobs = activateDelayedJobs;
		this.removeOnSuccess = removeOnSuccess;
		this.removeOnFailure = removeOnFailure;
		this.redisScanCount = redisScanCount;
		this.maxDelayedRaisePerRun = maxDelayedRaisePerRun;
		this.eventDispatchQueueCapacity = eventDispatchQueueCapacity;
		this.saveAllChunkSize = saveAllChunkSize;
		this.maxInFlightAsyncSaves = maxInFlightAsyncSaves;
		this.initialRedisFailureRetryDelay = initialRedisFailureRetryDelay;
		this.pollTimeout = pollTimeout;
		this.concurrency = concurrency;
		this.closeTimeout = closeTimeout;
		this.redissonClient = redissonClient;
	}

	/**
	 * A zero or negative Duration is always a spin or a rejected Redis argument, never "no delay".
	 *
	 * <p>An instance method (conventions §1), called from the constructor before the fields are
	 * assigned. Safe because it reads only its arguments and the class is {@code final}, so there is
	 * no override to dispatch to on a half-built object.
	 */
	private void requirePositive(Duration value, String name) {
		if (value == null || value.isZero() || value.isNegative()) {
			throw new IllegalArgumentException(name + " must be a positive Duration, was " + value);
		}
	}
}
