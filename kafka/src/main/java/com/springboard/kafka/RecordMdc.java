package com.springboard.kafka;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.MDC;

import com.springboard.context.CustomHeaders;
import com.springboard.utils.IdGenerator;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Puts a record's {@link CustomHeaders} entries into the thread's MDC, and puts the MDC back as it was.
 * A record without an acceptable {@code X-Req-Id} gets a fresh one, as an inbound HTTP request does in
 * springboard-web. A value longer than 256 characters or holding a control character is not put in MDC
 * (a warning names the header). A key the thread's MDC already holds is left alone, so filling it again
 * from the same record changes nothing.
 *
 * <p>The MDC is read once and written once, and put back once: Log4j copies the whole map on every put
 * and remove, so a put per header would copy it dozens of times per record.
 */
@Slf4j
@RequiredArgsConstructor
final class RecordMdc {

	private static final CustomHeaders[] HEADERS = CustomHeaders.values();

	private final IdGenerator idGenerator;
	private final HeaderValueRules rules = new HeaderValueRules();

	/** Fills the MDC from {@code record}; returns the MDC as it was, for {@link #restore}. */
	Map<String, String> fill(ConsumerRecord<?, ?> record) {
		Map<String, String> previous = MDC.getCopyOfContextMap();
		Map<String, String> context = previous == null ? new HashMap<>() : new HashMap<>(previous);
		for (CustomHeaders header : HEADERS) {
			String key = header.getKey();
			if (!context.containsKey(key)) {
				String value = fromHeader(record, key);
				if (value != null) {
					context.put(key, value);
				}
			}
		}
		String requestIdKey = CustomHeaders.REQUEST_ID_HEADER.getKey();
		if (!rules.isAcceptableRequestId(context.get(requestIdKey))) {
			context.put(requestIdKey, idGenerator.generateId());
		}
		MDC.setContextMap(context);
		return previous == null ? Map.of() : previous;
	}

	void restore(Map<String, String> previous) {
		if (previous.isEmpty()) {
			MDC.clear();
		} else {
			MDC.setContextMap(previous);
		}
	}

	private String fromHeader(ConsumerRecord<?, ?> record, String key) {
		Header header = record.headers().lastHeader(key);
		if (header == null || header.value() == null) {
			return null;
		}
		String value = new String(header.value(), StandardCharsets.UTF_8);
		if (rules.isAcceptable(value)) {
			return value;
		}
		log.warn("Ignoring context header {} on {}-{}@{}: {} characters or a control character",
				key, record.topic(), record.partition(), record.offset(), value.length());
		return null;
	}
}
