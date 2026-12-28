package com.springboard.redis.queue;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Per-job options. Field {@code delay} is an <b>absolute</b> epoch-millis timestamp, not a
 * duration. Nulls mean "unset" and are omitted from the serialized JSON.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class JobOptions {

	/** Creation time (epoch ms). */
	private long timestamp;

	/**
	 * Remaining retry attempts; null/absent is treated as zero. Volatile because a cached job's
	 * count is decremented by the pub/sub dispatcher thread on a {@code retrying} event while a
	 * producer thread may be reading it.
	 */
	private volatile Integer retries;

	/** Absolute fire time (epoch ms) for delayed jobs; null when not delayed. */
	private Long delay;

	/** Per-job processing timeout (ms); null for none. */
	private Long timeout;

	/** Backoff configuration for retries; null when unset. */
	private Backoff backoff;

	/**
	 * Correlation id ({@code X-Req-Id}) of whatever enqueued this job, captured at {@code save()}
	 * and restored into MDC while the handler runs. Without it a job executed 30 minutes after the
	 * request that scheduled it logs with no way back to that request. Null when the producer had
	 * no id in MDC; absent from the JSON entirely (the class is {@code NON_NULL}), so it is additive
	 * both ways against jobs written before this field existed.
	 */
	private String reqId;

	/** Most-recent-first stack traces from failed attempts. */
	private List<String> stacktraces = new ArrayList<>();

	/** {@code {strategy, delay}} backoff descriptor. */
	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	@JsonInclude(JsonInclude.Include.NON_NULL)
	public static final class Backoff {
		private String strategy;
		private long delay;
	}
}
