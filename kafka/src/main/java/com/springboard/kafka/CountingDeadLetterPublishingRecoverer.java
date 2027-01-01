package com.springboard.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Publishes a record that ran out of retries to {@code <topic>-dlt}, same partition, with Spring
 * Kafka's exception headers, then counts it: {@code springboard.kafka.dlt.records}, tagged with the
 * original {@code topic} and the {@code exception}'s simple name.
 *
 * <p>The value goes out as the bytes the record was received with, kept by
 * {@link RawValueDeserializer}, so fields the consumer's class doesn't know survive a replay. A value
 * that couldn't be read goes out as its raw bytes, as Spring Kafka does. Without either (a record
 * from a factory springboard didn't build) the value is written again by type.
 *
 * <p>The count follows a publish the broker acknowledged. A publish that fails throws, the offset
 * is not committed and the record is delivered again, so a record is never dropped and never
 * counted without having landed.
 */
public class CountingDeadLetterPublishingRecoverer extends DeadLetterPublishingRecoverer {

	static final String METRIC_NAME = "springboard.kafka.dlt.records";

	private final MeterRegistry meterRegistry;
	private final FailureTags failureTags = new FailureTags();

	public CountingDeadLetterPublishingRecoverer(KafkaOperations<?, ?> template, MeterRegistry meterRegistry) {
		super(template);
		this.meterRegistry = meterRegistry;
	}

	@Override
	protected ProducerRecord<Object, Object> createProducerRecord(ConsumerRecord<?, ?> record,
			TopicPartition topicPartition, Headers headers, byte[] key, byte[] value) {
		Header received = headers.lastHeader(RawValueDeserializer.HEADER);
		headers.remove(RawValueDeserializer.HEADER);
		byte[] original = value == null && received != null ? received.value() : value;
		return super.createProducerRecord(record, topicPartition, headers, key, original);
	}

	/** The two-argument {@code accept} delegates here, so every publish is counted once. */
	@Override
	public void accept(ConsumerRecord<?, ?> record, Consumer<?, ?> consumer, Exception exception) {
		super.accept(record, consumer, exception);
		Counter.builder(METRIC_NAME)
				.description("Records published to a dead-letter topic")
				.tag("topic", record.topic())
				.tag("exception", failureTags.exceptionName(exception))
				.register(meterRegistry)
				.increment();
	}
}
