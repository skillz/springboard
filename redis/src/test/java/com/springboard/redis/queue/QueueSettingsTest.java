package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

/** Unit coverage of {@link QueueSettings} validation (no Redis needed). */
class QueueSettingsTest {

	private QueueSettings.Builder validBuilder() {
		return QueueSettings.builder().redissonClient(mock(RedissonClient.class));
	}

	@Test
	void requiresARedissonClient() {
		assertThatThrownBy(() -> QueueSettings.builder().build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("redissonClient");
	}

	@Test
	void buildsWithDefaults() {
		QueueSettings settings = validBuilder().build();
		assertThat(settings.getConcurrency()).isEqualTo(1);
		assertThat(settings.isRemoveOnSuccess()).as("succeeded jobs are deleted, not kept forever").isTrue();
		assertThat(settings.isActivateDelayedJobs()).as("delayed jobs and retry backoffs become due").isTrue();
		assertThat(settings.isRemoveOnFailure()).isFalse();
	}

	/** The yaml defaults and the builder's must agree, or a queue built by hand behaves differently from one built by the factory. */
	@Test
	void yamlDefaultsMatchTheBuilders() {
		QueueConfig config = new QueueConfig();
		QueueSettings settings = validBuilder().build();
		assertThat(config.isRemoveOnSuccess()).isEqualTo(settings.isRemoveOnSuccess());
		assertThat(config.isActivateDelayedJobs()).isEqualTo(settings.isActivateDelayedJobs());
		assertThat(config.isRemoveOnFailure()).isEqualTo(settings.isRemoveOnFailure());
		assertThat(config.isStoreJobs()).isEqualTo(settings.isStoreJobs());
		assertThat(config.isGetEvents()).isEqualTo(settings.isGetEvents());
	}

	@Test
	void rejectsNonPositiveConcurrency() {
		assertThatThrownBy(() -> validBuilder().concurrency(0).build())
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsNonPositiveBounds() {
		assertThatThrownBy(() -> validBuilder().saveAllChunkSize(0).build())
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> validBuilder().maxDelayedRaisePerRun(0).build())
				.isInstanceOf(IllegalArgumentException.class);
	}

	/**
	 * The builder is the path Spring's {@code @Validated} binder does not cover -- every unit test
	 * and any consumer wiring a queue by hand reaches it directly -- so the Duration floor has to be
	 * enforced here too, not only on {@link QueueConfig}.
	 */
	@Test
	void rejectsZeroOrNegativeDurations() {
		assertThatThrownBy(() -> validBuilder().initialRedisFailureRetryDelay(Duration.ZERO).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("initialRedisFailureRetryDelay");
		assertThatThrownBy(() -> validBuilder().stallInterval(Duration.ZERO).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("stallInterval");
		assertThatThrownBy(() -> validBuilder().pollTimeout(Duration.ofMillis(-1)).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("pollTimeout");
		assertThatThrownBy(() -> validBuilder().closeTimeout(null).build())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("closeTimeout");
	}

	@Test
	void acceptsAOneMillisecondDuration() {
		QueueSettings settings = validBuilder()
				.initialRedisFailureRetryDelay(Duration.ofMillis(1))
				.build();
		assertThat(settings.getInitialRedisFailureRetryDelay()).isEqualTo(Duration.ofMillis(1));
	}
}
