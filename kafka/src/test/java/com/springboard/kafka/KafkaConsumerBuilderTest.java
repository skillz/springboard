package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.junit.jupiter.api.Test;

class KafkaConsumerBuilderTest {

	@Test
	void groupAndClass_only_setTheGroupAndTurnAutoCommitOff() {
		assertThat(builder().overrides()).containsExactlyInAnyOrderEntriesOf(Map.of(
				ConsumerConfig.GROUP_ID_CONFIG, "cashier-orders",
				ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false));
	}

	@Test
	void everySetting_becomesItsKafkaKey() {
		Map<String, Object> overrides = builder()
				.autoOffsetReset("latest")
				.maxPollRecords(100)
				.fetchMinBytes(1_024)
				.fetchMaxWaitMs(200)
				.maxPollIntervalMs(600_000)
				.sessionTimeoutMs(30_000)
				.heartbeatIntervalMs(2_000)
				.overrides();

		assertThat(overrides).containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest")
				.containsEntry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100)
				.containsEntry(ConsumerConfig.FETCH_MIN_BYTES_CONFIG, 1_024)
				.containsEntry(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, 200)
				.containsEntry(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 600_000)
				.containsEntry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 30_000)
				.containsEntry(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 2_000);
	}

	@Test
	void autoCommit_staysOff_evenWhenRawPropertiesTurnItOn() {
		Map<String, Object> overrides = builder()
				.properties(Map.of(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, true, ConsumerConfig.GROUP_ID_CONFIG, "other",
						ConsumerConfig.CLIENT_RACK_CONFIG, "use1-az1"))
				.overrides();

		assertThat(overrides).containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
				.containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "cashier-orders")
				.containsEntry(ConsumerConfig.CLIENT_RACK_CONFIG, "use1-az1");
	}

	@Test
	void trustedPackages_defaultToTheClassPackage() {
		assertThat(builder().effectiveTrustedPackages()).containsExactly("com.springboard.kafka");
		assertThat(builder().trustedPackages("com.a", "com.b").effectiveTrustedPackages()).containsExactly("com.a", "com.b");
	}

	@Test
	void missingGroupOrClass_fails() {
		assertThatThrownBy(() -> KafkaConsumerBuilder.<OrderMessage>builder().clazz(OrderMessage.class).overrides())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("groupId");
		assertThatThrownBy(() -> KafkaConsumerBuilder.<OrderMessage>builder().groupId("g").overrides())
				.isInstanceOf(NullPointerException.class).hasMessageContaining("clazz");
	}

	@Test
	void listenerSettings_areKeptForTheFactory() {
		KafkaConsumerBuilder<OrderMessage> builder = builder().concurrency(3).batchListener(true).micrometerEnabled(false);

		assertThat(builder.getConcurrency()).isEqualTo(3);
		assertThat(builder.getBatchListener()).isTrue();
		assertThat(builder().getBatchListener()).isNull();
		assertThat(builder.getMicrometerEnabled()).isFalse();
		assertThat(builder().getConcurrency()).isNull();
		assertThat(builder().getMicrometerEnabled()).isNull();
	}

	private KafkaConsumerBuilder<OrderMessage> builder() {
		return KafkaConsumerBuilder.<OrderMessage>builder().groupId("cashier-orders").clazz(OrderMessage.class);
	}
}
