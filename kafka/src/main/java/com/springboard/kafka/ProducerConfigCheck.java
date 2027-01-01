package com.springboard.kafka;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/**
 * Runs Kafka's own checks on a producer's settings when its factory is built, at startup, rather than
 * when the first send creates the producer. springboard turns idempotence on explicitly, so
 * {@code acks: 1} or {@code retries: 0} in yaml is an error Kafka would otherwise raise only then.
 */
final class ProducerConfigCheck {

	/** Throws Kafka's {@code ConfigException} when {@code config} isn't a valid producer config. */
	void check(Map<String, Object> config) {
		Map<String, Object> checked = new HashMap<>(config);
		// Factories built with serializer instances carry no serializer classes, which Kafka requires.
		checked.putIfAbsent(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
		checked.putIfAbsent(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
		new ProducerConfig(checked);
	}
}
