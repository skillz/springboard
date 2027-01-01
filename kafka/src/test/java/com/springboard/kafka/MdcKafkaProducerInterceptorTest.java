package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.springboard.context.CustomHeaders;

class MdcKafkaProducerInterceptorTest {

	private final MdcKafkaProducerInterceptor<String, Object> interceptor = new MdcKafkaProducerInterceptor<>();

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void everyContextHeaderInMdc_isSent() {
		for (CustomHeaders header : CustomHeaders.values()) {
			MDC.put(header.getKey(), "v-" + header.name());
		}

		ProducerRecord<String, Object> record = interceptor.onSend(new ProducerRecord<>("orders", "k", "v"));

		for (CustomHeaders header : CustomHeaders.values()) {
			assertThat(header(record, header.getKey())).isEqualTo("v-" + header.name());
		}
	}

	@Test
	void receivedValueHeader_copiedFromAConsumedRecord_isNotSentOn() {
		ConsumerRecord<String, String> received = new ConsumerRecord<>("orders", 0, 1L, "k", "v");
		received.headers().add(RawValueDeserializer.HEADER, "{\"id\":1}".getBytes(StandardCharsets.UTF_8));
		received.headers().add("trace", "t-1".getBytes(StandardCharsets.UTF_8));

		ProducerRecord<String, Object> record = interceptor
				.onSend(new ProducerRecord<>("shipments", null, "k", "v", received.headers()));

		assertThat(record.headers().lastHeader(RawValueDeserializer.HEADER)).isNull();
		assertThat(header(record, "trace")).isEqualTo("t-1");
	}

	@Test
	void recordSentAgain_withItsHeadersClosed_goesThroughUnchanged() {
		ProducerRecord<String, Object> record = new ProducerRecord<>("orders", "k", "v");
		((RecordHeaders) record.headers()).setReadOnly();

		assertThat(interceptor.onSend(record)).isSameAs(record);
	}

	@Test
	void callersHeader_wins_andIsSentOnce() {
		MDC.put("X-Req-Id", "from-mdc");
		ProducerRecord<String, Object> record = new ProducerRecord<>("orders", "k", "v");
		record.headers().add("X-Req-Id", "from-caller".getBytes(StandardCharsets.UTF_8));

		interceptor.onSend(record);

		assertThat(record.headers().headers("X-Req-Id")).hasSize(1);
		assertThat(header(record, "X-Req-Id")).isEqualTo("from-caller");
	}

	@Test
	void keyWithoutMdcValue_isNotSent() {
		MDC.put("X-User-Id", "42");

		ProducerRecord<String, Object> record = interceptor.onSend(new ProducerRecord<>("orders", "k", "v"));

		assertThat(record.headers().toArray()).hasSize(1);
		assertThat(header(record, "X-User-Id")).isEqualTo("42");
	}

	@Test
	void valueTooLongOrWithControlCharacter_isNotSent() {
		MDC.put("X-City", "a".repeat(257));
		MDC.put("X-Region", "line\nbreak");
		MDC.put("X-Country", "BR");

		ProducerRecord<String, Object> record = interceptor.onSend(new ProducerRecord<>("orders", "k", "v"));

		assertThat(record.headers().lastHeader("X-City")).isNull();
		assertThat(record.headers().lastHeader("X-Region")).isNull();
		assertThat(header(record, "X-Country")).isEqualTo("BR");
	}

	@Test
	void otherMdcKeys_areNotSent() {
		MDC.put("clientIp", "10.0.0.1");

		ProducerRecord<String, Object> record = interceptor.onSend(new ProducerRecord<>("orders", "k", "v"));

		assertThat(record.headers().toArray()).isEmpty();
	}

	private String header(ProducerRecord<?, ?> record, String key) {
		return new String(record.headers().lastHeader(key).value(), StandardCharsets.UTF_8);
	}
}
