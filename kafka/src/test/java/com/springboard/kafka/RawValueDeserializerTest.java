package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;

class RawValueDeserializerTest {

	private final RawValueDeserializer<String> deserializer = new RawValueDeserializer<>(new StringDeserializer());

	@Test
	void readValue_keepsTheBytesItArrivedWith() {
		Headers headers = new RecordHeaders();
		byte[] data = "hello".getBytes(StandardCharsets.UTF_8);

		assertThat(deserializer.deserialize("orders", headers, data)).isEqualTo("hello");

		assertThat(headers.lastHeader(RawValueDeserializer.HEADER).value()).isSameAs(data);
	}

	@Test
	void readWithoutHeaders_isTheDelegatesValue() {
		assertThat(deserializer.deserialize("orders", "hello".getBytes(StandardCharsets.UTF_8))).isEqualTo("hello");
	}

	@Test
	void nullValue_addsNothing() {
		Headers headers = new RecordHeaders();

		assertThat(deserializer.deserialize("orders", headers, (byte[]) null)).isNull();

		assertThat(headers.lastHeader(RawValueDeserializer.HEADER)).isNull();
	}
}
