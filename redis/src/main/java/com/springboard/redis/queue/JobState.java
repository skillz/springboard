package com.springboard.redis.queue;


/**
 * The five buckets a job can be inspected in via {@link Queue#getJobs} (list/zset: {@link #WAITING},
 * {@link #ACTIVE}, {@link #DELAYED}) or {@link Queue#getJobsFromSet} (set: {@link #SUCCEEDED},
 * {@link #FAILED}).
 *
 * <p>Replaces a raw {@code String type} parameter that was validated only at runtime — a typo threw
 * {@code IllegalArgumentException} from inside the call instead of failing to compile. Deliberately a
 * single enum rather than one per method: it mirrors {@link HealthCheck}'s five fields exactly, and
 * each method still validates that the constant belongs to its own bucket (passing {@link #SUCCEEDED}
 * to {@link Queue#getJobs} is a valid constant used in the wrong place, which no enum split removes).
 *
 * <p>Carries its own key suffix, the same shape {@link JobStatus} already uses for the wire form of a
 * job's lifecycle status — one constructor argument per constant, no per-caller dispatch.
 */
public enum JobState {
	WAITING("waiting"),
	ACTIVE("active"),
	DELAYED("delayed"),
	SUCCEEDED("succeeded"),
	FAILED("failed");

	private final String suffix;

	JobState(String suffix) {
		this.suffix = suffix;
	}

	/** The Redis key backing this state, for the given queue's namespace. */
	public String key(RedisKeys keys) {
		return keys.key(suffix);
	}
}
