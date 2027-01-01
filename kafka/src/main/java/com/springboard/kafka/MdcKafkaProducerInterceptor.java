package com.springboard.kafka;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.slf4j.MDC;

import com.springboard.context.CustomHeaders;

import lombok.extern.slf4j.Slf4j;

/**
 * Copies every {@link CustomHeaders} entry in the sending thread's MDC onto the record's headers.
 * Kafka calls {@code onSend} on the thread that calls {@code send}, so the MDC is the caller's.
 *
 * <p>A header the caller already put on the record wins. A key with no MDC value is not sent, and
 * neither is a value longer than 256 characters or holding a control character (a warning names
 * the header). Kafka creates the interceptor from {@code interceptor.classes}, so it is not a bean.
 *
 * <p>It also drops {@link RawValueDeserializer}'s header, so a listener that sends a record's headers
 * on doesn't send a second copy of the value it received.
 */
@Slf4j
public class MdcKafkaProducerInterceptor<K, V> implements ProducerInterceptor<K, V> {

	private static final CustomHeaders[] HEADERS = CustomHeaders.values();

	private final HeaderValueRules rules = new HeaderValueRules();

	@Override
	public ProducerRecord<K, V> onSend(ProducerRecord<K, V> record) {
		if (record.headers().lastHeader(RawValueDeserializer.HEADER) != null) {
			record.headers().remove(RawValueDeserializer.HEADER);
		}
		for (CustomHeaders header : HEADERS) {
			addIfAbsent(record, header.getKey(), MDC.get(header.getKey()));
		}
		return record;
	}

	private void addIfAbsent(ProducerRecord<K, V> record, String key, String value) {
		if (value == null || record.headers().lastHeader(key) != null) {
			return;
		}
		if (!rules.isAcceptable(value)) {
			log.warn("Not sending context header {} to topic {}: {} characters or a control character",
					key, record.topic(), value.length());
			return;
		}
		record.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
	}

	@Override
	public void onAcknowledgement(RecordMetadata metadata, Exception exception) {
		// Nothing to do once the broker answers.
	}

	@Override
	public void close() {
		// Holds no resources.
	}

	@Override
	public void configure(Map<String, ?> configs) {
		// No settings.
	}
}
