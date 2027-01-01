package com.springboard.kafka;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.RetryListener;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Counts every failed delivery of a record: {@code springboard.kafka.retry.attempts}, tagged with
 * the record's {@code topic}, the {@code attempt} that just failed (1 for the first delivery) and
 * the {@code exception}'s simple name. A rising rate means a dependency is struggling;
 * {@code springboard.kafka.dlt.records} says when records are being given up on.
 *
 * <p>Spring reports failures through different callbacks depending on the path, and this evens
 * them out so each failed delivery of a record counts once:
 * <ul>
 * <li>A batch that failed as a whole counts once per record it held, per attempt.</li>
 * <li>A batch failure that names its record ({@code BatchListenerFailedException}) is counted for
 * that record alone, when Spring reports it as a record failure.</li>
 * <li>With {@code maxAttempts} 1 Spring reports no failed delivery of a record, only its recovery,
 * so the recovery is counted instead.</li>
 * </ul>
 */
public class MetricsRetryListener implements RetryListener {

	static final String METRIC_NAME = "springboard.kafka.retry.attempts";

	private final MeterRegistry meterRegistry;
	private final boolean countRecoveries;
	private final FailureTags failureTags = new FailureTags();

	/** {@code maxAttempts}: the error handler's deliveries in all, as {@link KafkaRetryConfig} counts them. */
	public MetricsRetryListener(MeterRegistry meterRegistry, int maxAttempts) {
		this.meterRegistry = meterRegistry;
		this.countRecoveries = maxAttempts == 1;
	}

	@Override
	public void failedDelivery(ConsumerRecord<?, ?> record, Exception ex, int deliveryAttempt) {
		counter(record.topic(), deliveryAttempt, ex).increment();
	}

	@Override
	public void recovered(ConsumerRecord<?, ?> record, Exception ex) {
		if (countRecoveries) {
			counter(record.topic(), 1, ex).increment();
		}
	}

	/** The delivery before a recovery failed whether or not the recovery then does. */
	@Override
	public void recoveryFailed(ConsumerRecord<?, ?> record, Exception original, Exception failure) {
		recovered(record, original);
	}

	@Override
	public void failedDelivery(ConsumerRecords<?, ?> records, Exception ex, int deliveryAttempt) {
		if (ExceptionUtils.indexOfType(ex, BatchListenerFailedException.class) >= 0) {
			return;
		}
		for (TopicPartition partition : records.partitions()) {
			counter(partition.topic(), deliveryAttempt, ex).increment(records.records(partition).size());
		}
	}

	private Counter counter(String topic, int attempt, Exception ex) {
		return Counter.builder(METRIC_NAME)
				.description("Failed deliveries of a record to its listener")
				.tag("topic", topic)
				.tag("attempt", Integer.toString(attempt))
				.tag("exception", failureTags.exceptionName(ex))
				.register(meterRegistry);
	}
}
