package com.springboard.kafka;

import java.util.Map;

import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.serialization.Deserializer;

/**
 * Keeps the bytes each value arrived with, in a header on the consumer record, so a record that fails
 * its listener reaches its dead-letter topic exactly as it was received rather than written again from
 * the consumer's class, which would drop the fields that class doesn't know
 * ({@link CountingDeadLetterPublishingRecoverer} sends these bytes and removes the header).
 *
 * <p>The bytes are the array Kafka already allocated for the value, not a copy, so a record holds
 * them for as long as the record itself is held: at most one poll's worth per consumer.
 */
final class RawValueDeserializer<T> implements Deserializer<T> {

	static final String HEADER = "springboard_raw_value";

	private final Deserializer<T> delegate;

	RawValueDeserializer(Deserializer<T> delegate) {
		this.delegate = delegate;
	}

	@Override
	public void configure(Map<String, ?> configs, boolean isKey) {
		delegate.configure(configs, isKey);
	}

	@Override
	public T deserialize(String topic, byte[] data) {
		return delegate.deserialize(topic, data);
	}

	@Override
	public T deserialize(String topic, Headers headers, byte[] data) {
		T value = delegate.deserialize(topic, headers, data);
		if (data != null) {
			headers.add(HEADER, data);
		}
		return value;
	}

	@Override
	public void close() {
		delegate.close();
	}
}
