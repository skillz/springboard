package com.springboard.redis.queue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Terminal/transitional status of a {@link Job}. Serializes to lowercase strings used in the
 * {@code jobs} hash JSON and in {@code events} pub/sub messages.
 */
public enum JobStatus {
	CREATED("created"),
	SUCCEEDED("succeeded"),
	FAILED("failed"),
	RETRYING("retrying");

	private final String wire;

	JobStatus(String wire) {
		this.wire = wire;
	}

	@JsonValue
	public String wire() {
		return wire;
	}

	@JsonCreator
	public static JobStatus fromWire(String value) {
		for (JobStatus s : values()) {
			if (s.wire.equals(value)) {
				return s;
			}
		}
		throw new IllegalArgumentException("unknown job status: " + value);
	}
}
