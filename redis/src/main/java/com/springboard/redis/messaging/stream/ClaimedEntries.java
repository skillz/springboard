package com.springboard.redis.messaging.stream;

import java.util.Map;

import org.redisson.api.stream.StreamMessageId;

/**
 * One page of entries taken over by {@link RedisStreamClient#autoClaim}: the entries, and the pending
 * list position to continue from. Pass {@code nextId} to the next call until {@link #isLast()}.
 */
public record ClaimedEntries(Map<StreamMessageId, Map<String, String>> entries, StreamMessageId nextId) {

	/** Whether this page reached the end of the pending list (Redis answered a {@code 0-0} cursor). */
	public boolean isLast() {
		return nextId.getId0() == 0 && nextId.getId1() == 0;
	}
}
