package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;

class KafkaProducerBuilderTest {

	@Test
	void onlyTheTopic_overridesNothing() {
		assertThat(KafkaProducerBuilder.<OrderMessage>builder().topic("orders").overrides()).isEmpty();
	}

	@Test
	void everySetting_becomesItsKafkaKey() {
		Map<String, Object> overrides = KafkaProducerBuilder.<OrderMessage>builder()
				.topic("telemetry")
				.idempotence(false)
				.acks("1")
				.retries(3)
				.retryBackoffMs(200)
				.lingerMs(50)
				.batchSize(65_536)
				.bufferMemory(16_777_216L)
				.compressionType("zstd")
				.overrides();

		assertThat(overrides).containsExactlyInAnyOrderEntriesOf(Map.of(
				ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false,
				ProducerConfig.ACKS_CONFIG, "1",
				ProducerConfig.RETRIES_CONFIG, 3,
				ProducerConfig.RETRY_BACKOFF_MS_CONFIG, 200,
				ProducerConfig.LINGER_MS_CONFIG, 50,
				ProducerConfig.BATCH_SIZE_CONFIG, 65_536,
				ProducerConfig.BUFFER_MEMORY_CONFIG, 16_777_216L,
				ProducerConfig.COMPRESSION_TYPE_CONFIG, "zstd"));
	}

	@Test
	void rawProperties_areApplied_andNamedSettingsWinOverThem() {
		Map<String, Object> overrides = KafkaProducerBuilder.<OrderMessage>builder()
				.topic("orders")
				.properties(Map.of(ProducerConfig.LINGER_MS_CONFIG, 1, ProducerConfig.MAX_BLOCK_MS_CONFIG, 1_000))
				.lingerMs(20)
				.overrides();

		assertThat(overrides).containsEntry(ProducerConfig.LINGER_MS_CONFIG, 20)
				.containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, 1_000);
	}

	@Test
	void blankTopic_fails() {
		assertThatThrownBy(() -> KafkaProducerBuilder.<OrderMessage>builder().overrides())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("topic");
		assertThatThrownBy(() -> KafkaProducerBuilder.<OrderMessage>builder().topic(" ").overrides())
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void acksAll_isFineWithIdempotence() {
		assertThat(KafkaProducerBuilder.<OrderMessage>builder().topic("orders").acks("all").overrides())
				.containsEntry(ProducerConfig.ACKS_CONFIG, "all");
		assertThat(KafkaProducerBuilder.<OrderMessage>builder().topic("orders").acks("-1").overrides())
				.containsEntry(ProducerConfig.ACKS_CONFIG, "-1");
	}

	@Test
	void micrometer_isOnByDefault() {
		assertThat(KafkaProducerBuilder.<OrderMessage>builder().isMicrometerEnabled()).isTrue();
		assertThat(KafkaProducerBuilder.<OrderMessage>builder().micrometerEnabled(false).isMicrometerEnabled()).isFalse();
	}
}
