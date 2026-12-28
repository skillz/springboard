package com.springboard.redis.messaging.stream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * Builder validation, which needs no Redis.
 *
 * <p>Each rejected value would otherwise fail silently at runtime: both loops run on tasks whose
 * result nobody reads, so an exception thrown inside one ends that thread with no log line. A null
 * reclaim interval means a pod that never reclaims a dead pod's work; a zero error backoff turns a
 * Redis outage into a hot retry loop.
 */
class RedisStreamConsumerBuilderTest {

	@Test
	void rejectsMissingRequiredFields() {
		assertThatThrownBy(() -> base().stream(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("stream is required");

		assertThatThrownBy(() -> base().group(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("group is required");

		assertThatThrownBy(() -> base().consumer(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("consumer is required");

		assertThatThrownBy(() -> base().handler(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("handler is required");

		assertThatThrownBy(() -> base().batchSize(0).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("batchSize must be positive");
	}

	@Test
	void rejectsNullDurations() {
		assertThatThrownBy(() -> base().blockTimeout(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("blockTimeout must be a positive Duration");

		assertThatThrownBy(() -> base().errorBackoff(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("errorBackoff must be a positive Duration");

		assertThatThrownBy(() -> base().reclaimIdle(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("reclaimIdle must be a positive Duration");

		assertThatThrownBy(() -> base().reclaimInterval(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("reclaimInterval must be a positive Duration");
	}

	/** Zero is the value a "retry immediately" intuition produces, and it is the dangerous one. */
	@Test
	void rejectsZeroDurations() {
		assertThatThrownBy(() -> base().errorBackoff(Duration.ZERO).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("errorBackoff must be a positive Duration");

		assertThatThrownBy(() -> base().blockTimeout(Duration.ZERO).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("blockTimeout must be a positive Duration");

		assertThatThrownBy(() -> base().reclaimInterval(Duration.ZERO).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("reclaimInterval must be a positive Duration");
	}

	@Test
	void rejectsNegativeDurations() {
		assertThatThrownBy(() -> base().errorBackoff(Duration.ofMillis(-1)).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("errorBackoff must be a positive Duration");
	}

	private RedisStreamConsumer.Builder base() {
		return RedisStreamConsumer.builder()
				.streamClient(mock(RedisStreamClient.class))
				.stream("ws:stream:test")
				.group("test-group")
				.consumer("pod-1")
				.handler(fields -> { });
	}
}
