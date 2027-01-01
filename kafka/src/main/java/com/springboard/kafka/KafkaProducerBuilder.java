package com.springboard.kafka;

import java.util.HashMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.kafka.clients.producer.ProducerConfig;

import com.google.common.base.Preconditions;

import lombok.AccessLevel;
import lombok.Getter;

/**
 * Describes the producer for one topic; {@link KafkaProducerRegistry#register} turns it into a
 * {@code KafkaTemplate}. The connection (bootstrap servers, TLS, SASL) and the defaults come from
 * {@code spring.kafka.*}; a setting made here overrides them for this topic only.
 *
 * <p>Topics whose settings end up the same share one Kafka producer, so most services run exactly
 * one. A topic with its own settings gets a producer of its own.
 */
@Getter(AccessLevel.PACKAGE)
public class KafkaProducerBuilder<T extends KafkaMessage<?>> {

	private String topic;
	private Boolean idempotence;
	private String acks;
	private Integer retries;
	private Integer retryBackoffMs;
	private Integer lingerMs;
	private Integer batchSize;
	private Long bufferMemory;
	private String compressionType;
	private boolean micrometerEnabled = true;
	private Map<String, Object> properties = Map.of();

	public static <T extends KafkaMessage<?>> KafkaProducerBuilder<T> builder() {
		return new KafkaProducerBuilder<>();
	}

	/** The topic this template sends to by default ({@code sendDefault}); also the registry key. */
	public KafkaProducerBuilder<T> topic(String topic) {
		this.topic = topic;
		return this;
	}

	/**
	 * On by default: the broker drops duplicates from the producer's own retries and keeps their
	 * order. Turn off only where duplicates and reordering don't matter, together with
	 * {@link #acks(String)}.
	 */
	public KafkaProducerBuilder<T> idempotence(boolean idempotence) {
		this.idempotence = idempotence;
		return this;
	}

	/**
	 * {@code all} by default. Anything else needs idempotence off, here or in yaml: Kafka's own check
	 * fails {@code register} with a {@code ConfigException} otherwise.
	 */
	public KafkaProducerBuilder<T> acks(String acks) {
		this.acks = acks;
		return this;
	}

	public KafkaProducerBuilder<T> retries(int retries) {
		this.retries = retries;
		return this;
	}

	public KafkaProducerBuilder<T> retryBackoffMs(int retryBackoffMs) {
		this.retryBackoffMs = retryBackoffMs;
		return this;
	}

	public KafkaProducerBuilder<T> lingerMs(int lingerMs) {
		this.lingerMs = lingerMs;
		return this;
	}

	public KafkaProducerBuilder<T> batchSize(int batchSize) {
		this.batchSize = batchSize;
		return this;
	}

	public KafkaProducerBuilder<T> bufferMemory(long bufferMemory) {
		this.bufferMemory = bufferMemory;
		return this;
	}

	/** {@code none}, {@code gzip}, {@code lz4}, {@code snappy} or {@code zstd}. */
	public KafkaProducerBuilder<T> compressionType(String compressionType) {
		this.compressionType = compressionType;
		return this;
	}

	/** The {@code spring.kafka.template} timer for this topic; on by default. */
	public KafkaProducerBuilder<T> micrometerEnabled(boolean micrometerEnabled) {
		this.micrometerEnabled = micrometerEnabled;
		return this;
	}

	/** Raw Kafka producer settings for this topic, applied over {@code spring.kafka.*}. */
	public KafkaProducerBuilder<T> properties(Map<String, Object> properties) {
		this.properties = Map.copyOf(properties);
		return this;
	}

	/** The settings this builder overrides, as Kafka producer config. */
	Map<String, Object> overrides() {
		Preconditions.checkArgument(StringUtils.isNotBlank(topic), "topic cannot be blank");
		Map<String, Object> overrides = new HashMap<>(properties);
		putIfSet(overrides, ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, idempotence);
		putIfSet(overrides, ProducerConfig.ACKS_CONFIG, acks);
		putIfSet(overrides, ProducerConfig.RETRIES_CONFIG, retries);
		putIfSet(overrides, ProducerConfig.RETRY_BACKOFF_MS_CONFIG, retryBackoffMs);
		putIfSet(overrides, ProducerConfig.LINGER_MS_CONFIG, lingerMs);
		putIfSet(overrides, ProducerConfig.BATCH_SIZE_CONFIG, batchSize);
		putIfSet(overrides, ProducerConfig.BUFFER_MEMORY_CONFIG, bufferMemory);
		putIfSet(overrides, ProducerConfig.COMPRESSION_TYPE_CONFIG, compressionType);
		return overrides;
	}

	private void putIfSet(Map<String, Object> config, String key, Object value) {
		if (value != null) {
			config.put(key, value);
		}
	}
}
