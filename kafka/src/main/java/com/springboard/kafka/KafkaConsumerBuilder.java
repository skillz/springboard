package com.springboard.kafka;

import java.util.HashMap;
import java.util.Map;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.springframework.kafka.listener.CommonErrorHandler;

import com.google.common.base.Preconditions;

import lombok.AccessLevel;
import lombok.Getter;

/**
 * Describes the listener container factory for one consumer group and message type;
 * {@link KafkaListenerFactories#create} builds it. The connection and the defaults come from
 * {@code spring.kafka.*}; a setting made here overrides them for this factory only.
 *
 * <p>Values are read as JSON into {@code clazz}, or into the class a record's {@code __TypeId__}
 * header names when that class is in a trusted package. Offsets are committed by the container
 * once the listener returns; a listener that throws is retried, then dead-lettered.
 */
@Getter(AccessLevel.PACKAGE)
public class KafkaConsumerBuilder<T extends KafkaMessage<?>> {

	private String groupId;
	private Class<T> clazz;
	private String[] trustedPackages;
	private Integer concurrency;
	private String autoOffsetReset;
	private Integer maxPollRecords;
	private Integer fetchMinBytes;
	private Integer fetchMaxWaitMs;
	private Integer maxPollIntervalMs;
	private Integer sessionTimeoutMs;
	private Integer heartbeatIntervalMs;
	private Boolean batchListener;
	private Boolean micrometerEnabled;
	private Map<String, Object> properties = Map.of();
	private CommonErrorHandler errorHandler;

	public static <T extends KafkaMessage<?>> KafkaConsumerBuilder<T> builder() {
		return new KafkaConsumerBuilder<>();
	}

	public KafkaConsumerBuilder<T> groupId(String groupId) {
		this.groupId = groupId;
		return this;
	}

	/** The type each value is read into when the record names none. */
	public KafkaConsumerBuilder<T> clazz(Class<T> clazz) {
		this.clazz = clazz;
		return this;
	}

	/**
	 * Packages a {@code __TypeId__} header may name. Defaults to {@code clazz}'s package. Never
	 * {@code "*"} on a topic written from outside the organisation.
	 */
	public KafkaConsumerBuilder<T> trustedPackages(String... trustedPackages) {
		this.trustedPackages = trustedPackages.clone();
		return this;
	}

	/** Consumers per listener, each on its own virtual thread; more than the partition count sit idle. */
	public KafkaConsumerBuilder<T> concurrency(int concurrency) {
		this.concurrency = concurrency;
		return this;
	}

	/** {@code earliest} by default: a new group reads the topic from its start. */
	public KafkaConsumerBuilder<T> autoOffsetReset(String autoOffsetReset) {
		this.autoOffsetReset = autoOffsetReset;
		return this;
	}

	public KafkaConsumerBuilder<T> maxPollRecords(int maxPollRecords) {
		this.maxPollRecords = maxPollRecords;
		return this;
	}

	public KafkaConsumerBuilder<T> fetchMinBytes(int fetchMinBytes) {
		this.fetchMinBytes = fetchMinBytes;
		return this;
	}

	public KafkaConsumerBuilder<T> fetchMaxWaitMs(int fetchMaxWaitMs) {
		this.fetchMaxWaitMs = fetchMaxWaitMs;
		return this;
	}

	/** Longest gap between polls before the broker takes the partitions away; raise it for slow handlers. */
	public KafkaConsumerBuilder<T> maxPollIntervalMs(int maxPollIntervalMs) {
		this.maxPollIntervalMs = maxPollIntervalMs;
		return this;
	}

	public KafkaConsumerBuilder<T> sessionTimeoutMs(int sessionTimeoutMs) {
		this.sessionTimeoutMs = sessionTimeoutMs;
		return this;
	}

	public KafkaConsumerBuilder<T> heartbeatIntervalMs(int heartbeatIntervalMs) {
		this.heartbeatIntervalMs = heartbeatIntervalMs;
		return this;
	}

	/**
	 * Hands the listener a {@code List} of records per poll. To retry from the record that failed,
	 * the listener throws {@code BatchListenerFailedException} with its index; any other exception
	 * retries the whole batch, then dead-letters each of its records. MDC is not populated. Unset, the
	 * factory follows {@code spring.kafka.listener.type}.
	 */
	public KafkaConsumerBuilder<T> batchListener(boolean batchListener) {
		this.batchListener = batchListener;
		return this;
	}

	/** The {@code spring.kafka.listener} timer; on by default. */
	public KafkaConsumerBuilder<T> micrometerEnabled(boolean micrometerEnabled) {
		this.micrometerEnabled = micrometerEnabled;
		return this;
	}

	/** Raw Kafka consumer settings for this factory, applied over {@code spring.kafka.*}. */
	public KafkaConsumerBuilder<T> properties(Map<String, Object> properties) {
		this.properties = Map.copyOf(properties);
		return this;
	}

	/** Replaces springboard's retry-then-dead-letter handler for this factory only. */
	public KafkaConsumerBuilder<T> errorHandler(CommonErrorHandler errorHandler) {
		this.errorHandler = errorHandler;
		return this;
	}

	String[] effectiveTrustedPackages() {
		return ArrayUtils.isNotEmpty(trustedPackages) ? trustedPackages : new String[] { clazz.getPackageName() };
	}

	/** The settings this builder overrides, as Kafka consumer config. */
	Map<String, Object> overrides() {
		Preconditions.checkArgument(StringUtils.isNotBlank(groupId), "groupId cannot be blank");
		Preconditions.checkNotNull(clazz, "clazz cannot be null");
		Map<String, Object> overrides = new HashMap<>(properties);
		putIfSet(overrides, ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, autoOffsetReset);
		putIfSet(overrides, ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
		putIfSet(overrides, ConsumerConfig.FETCH_MIN_BYTES_CONFIG, fetchMinBytes);
		putIfSet(overrides, ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, fetchMaxWaitMs);
		putIfSet(overrides, ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, maxPollIntervalMs);
		putIfSet(overrides, ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, sessionTimeoutMs);
		putIfSet(overrides, ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, heartbeatIntervalMs);
		overrides.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
		// The container commits once the listener returns; Kafka's own timer would commit unhandled records.
		overrides.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
		return overrides;
	}

	private void putIfSet(Map<String, Object> config, String key, Object value) {
		if (value != null) {
			config.put(key, value);
		}
	}
}
