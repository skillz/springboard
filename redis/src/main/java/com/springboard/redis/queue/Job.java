package com.springboard.redis.queue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import lombok.Getter;

/**
 * A unit of work. Created via {@link Queue#createJob(Object)} and configured with the fluent
 * setters before {@link #save()}.
 *
 * <p>Note {@link #delayUntil} takes an <b>absolute</b> time; a time in the past is ignored (the job
 * is enqueued immediately).
 */
@Getter
public final class Job<T> {

	private final Queue<T> queue; // nullable for detached jobs (unit tests)
	private String id;
	private T data;
	private JobOptions options;
	/** Written by the pub/sub dispatcher thread while a producer thread may be reading it. */
	private volatile Object progress;
	private volatile JobStatus status;

	Job(Queue<T> queue, String id, T data, JobOptions options) {
		this.queue = queue;
		this.id = id;
		this.data = data;
		this.options = options != null ? options : new JobOptions();
		if (this.options.getTimestamp() == 0) {
			this.options.setTimestamp(System.currentTimeMillis());
		}
		if (this.options.getStacktraces() == null) {
			this.options.setStacktraces(new ArrayList<>());
		}
		this.progress = 0;
		this.status = JobStatus.CREATED;
	}

	/** Factory used by {@link JobCodec} to rebuild a stored job. */
	static <T> Job<T> restored(Queue<T> queue, String id, T data, JobOptions options,
							   JobStatus status, Object progress) {
		Job<T> job = new Job<>(queue, id, data, options);
		job.status = status;
		job.progress = progress;
		return job;
	}

	// --- accessors: getId/getData/getOptions/getProgress/getStatus/getQueue via @Getter ---

	void setIdInternal(String id) { this.id = id; }
	void setStatus(JobStatus status) { this.status = status; }
	void setProgress(Object progress) { this.progress = progress; }

	// --- fluent configuration ---

	public Job<T> setId(String id) {
		this.id = id;
		return this;
	}

	public Job<T> retries(int n) {
		if (n < 0) {
			throw new IllegalArgumentException("Retries cannot be negative");
		}
		options.setRetries(n);
		return this;
	}

	/** Schedule the job to run no earlier than the given absolute time. Past times are ignored. */
	public Job<T> delayUntil(long epochMillis) {
		if (epochMillis < 0) {
			throw new IllegalArgumentException("invalid delay timestamp");
		}
		if (epochMillis > System.currentTimeMillis()) {
			options.setDelay(epochMillis);
		}
		return this;
	}

	public Job<T> delayUntil(Instant when) {
		if (when == null) {
			throw new IllegalArgumentException("invalid delay timestamp");
		}
		return delayUntil(when.toEpochMilli());
	}

	/** Convenience: schedule {@code duration} from now. */
	public Job<T> delayFor(Duration duration) {
		return delayUntil(System.currentTimeMillis() + duration.toMillis());
	}

	public Job<T> timeout(long millis) {
		if (millis < 0) {
			throw new IllegalArgumentException("Timeout cannot be negative");
		}
		options.setTimeout(millis);
		return this;
	}

	public Job<T> timeout(Duration duration) {
		return timeout(duration.toMillis());
	}

	public Job<T> backoff(String strategy, long delay) {
		if (queue != null && !queue.backoffRegistry().has(strategy)) {
			throw new IllegalArgumentException("unknown strategy: " + strategy);
		}
		boolean invalidDelay = delay <= 0;
		if (!"immediate".equals(strategy) && invalidDelay) {
			throw new IllegalArgumentException("delay must be a positive integer");
		}
		options.setBackoff(new JobOptions.Backoff(strategy, delay));
		return this;
	}

	/**
	 * Delay (ms) before this job should be retried, or {@code -1} if it should not retry
	 * (no strategy or no remaining attempts).
	 */
	public long computeDelay() {
		String strategyName = options.getBackoff() != null ? options.getBackoff().getStrategy() : "immediate";
		boolean hasRetries = options.getRetries() != null && options.getRetries() > 0;
		BackoffStrategy strategy = hasRetries ? queue.backoffRegistry().get(strategyName) : null;
		return strategy != null ? strategy.nextDelayMillis(this) : -1;
	}

	// --- produce / mutate (delegate to the queue) ---

	public Job<T> save() {
		return queue.saveJob(this);
	}

	public CompletableFuture<Job<T>> saveAsync() {
		return queue.saveJobAsync(this);
	}

	public void reportProgress(Object progress) {
		queue.reportProgress(this, progress);
	}

	public Job<T> remove() {
		queue.removeJob(id);
		return this;
	}

	public Job<T> retry() {
		queue.retryJob(id);
		return this;
	}

	public boolean isInSet(String set) {
		return queue.isInSet(set, id);
	}
}
