package com.springboard.redis.queue;

import com.springboard.redis.cache.CacheKeyFormatter;

/**
 * Builds the per-queue Redis key namespace, {@code Queue:<name>:<sub>} — e.g.
 * {@code Queue:emails:waiting}.
 *
 * <p>Keys are produced by {@link CacheKeyFormatter#getQueueKey}, which owns the {@code Queue:}
 * namespace. That is deliberately the <b>only</b> prefix: the queue used to carry a second,
 * configurable one of its own, which duplicated the job the formatter already does. Two
 * applications sharing a Redis distinguish themselves by queue name.
 *
 * <p>Routing through the formatter also means a blank queue name fails loudly instead of silently
 * yielding {@code Queue::waiting}.
 *
 * <p>The formatter is called once per key <b>here in the constructor</b>, not at each use site: the
 * eleven fixed keys below are read by every component, and re-formatting a constant is pure waste.
 * The accessors stay field reads.
 */
final class RedisKeys {

	/** Positional: queue name, sub-key. Placeholders document order; binding is by index. */
	private static final String KEY_TEMPLATE = "%{queue}:%{sub}";

	private final String queueName;

	private final String id;
	private final String jobs;
	private final String waiting;
	private final String active;
	private final String delayed;
	private final String succeeded;
	private final String failed;
	private final String stalling;
	private final String stallBlock;
	private final String events;
	private final String earlierDelayed;

	public RedisKeys(String queueName) {
		this.queueName = queueName;
		this.id = key("id");
		this.jobs = key("jobs");
		this.waiting = key("waiting");
		this.active = key("active");
		this.delayed = key("delayed");
		this.succeeded = key("succeeded");
		this.failed = key("failed");
		this.stalling = key("stalling");
		this.stallBlock = key("stallBlock");
		this.events = key("events");
		this.earlierDelayed = key("earlierDelayed");
	}

	/**
	 * Key for an arbitrary sub-name. Deliberately not cached — unlike the eleven fixed accessors
	 * below, callers of this (e.g. {@code Queue#isInSet}, {@code JobState}) supply an arbitrary,
	 * unbounded sub-name.
	 */
	public String key(String sub) {
		return CacheKeyFormatter.getQueueKey(KEY_TEMPLATE, queueName, sub);
	}

	public String id()             { return id; }
	public String jobs()           { return jobs; }
	public String waiting()        { return waiting; }
	public String active()         { return active; }
	public String delayed()        { return delayed; }
	public String succeeded()      { return succeeded; }
	public String failed()         { return failed; }
	public String stalling()       { return stalling; }
	public String stallBlock()     { return stallBlock; }
	public String events()         { return events; }
	public String earlierDelayed() { return earlierDelayed; }
}
