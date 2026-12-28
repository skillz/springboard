package com.springboard.redis.cache;

/**
 * Builds Redis keys from the {@code %{name}} templates in a service's {@code CacheKeys} enum, under
 * one of four prefixes that keep the keyspaces apart: {@code Config:}, {@code Data:}, {@code Lock:}
 * and {@code Queue:}. One template can feed both {@link #getDataKey} and {@link #getLockKey}.
 *
 * <p>Arguments bind by position: the placeholder names document the order, they don't bind. Args in
 * the wrong order give a wrong but valid key. A wrong number of args, or a null or blank arg, throws
 * {@link IllegalArgumentException}.
 *
 * <p>A template is a constant from the {@code CacheKeys} enum, never a string with an id already
 * concatenated in: templates are parsed once and cached, and the cache keeps at most 10,000 of them.
 * An arg is taken as is, so one containing {@code :} can make two different arg lists produce the
 * same key; don't build args from unchecked input.
 *
 * <pre>{@code
 * String key = CacheKeyFormatter.getDataKey("User:%{userId}:Profile", "42"); // Data:User:42:Profile
 * }</pre>
 */
public final class CacheKeyFormatter {

	private static final KeyTemplates TEMPLATES = new KeyTemplates();

	private CacheKeyFormatter() {
	}

	public static String getConfigKey(String keyFormat, String... args) {
		return TEMPLATES.format("Config", keyFormat, args);
	}

	public static String getDataKey(String keyFormat, String... args) {
		return TEMPLATES.format("Data", keyFormat, args);
	}

	public static String getLockKey(String keyFormat, String... args) {
		return TEMPLATES.format("Lock", keyFormat, args);
	}

	/**
	 * Keys for queue structures (lists, sorted sets, channels). A queue's keys are working state, so
	 * they get their own prefix that a {@code Data:} eviction or flush never touches.
	 */
	public static String getQueueKey(String keyFormat, String... args) {
		return TEMPLATES.format("Queue", keyFormat, args);
	}
}
