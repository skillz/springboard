package com.springboard.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.springboard.exception.ObjectParserException;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import tools.jackson.core.type.TypeReference;

class DefaultObjectMapperTest {

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	static class Sample {
		private String name;
		private Instant at;
	}

	@Test
	void nullFieldsAreOmitted_andInstantIsIsoString() {
		String json = DefaultObjectMapper.convertObjectToJsonString(
				new Sample(null, Instant.parse("2026-12-21T10:15:30Z")));

		assertThat(json).isEqualTo("{\"at\":\"2026-12-21T10:15:30Z\"}");
	}

	@Test
	void roundTrip_ignoresUnknownFields() {
		Sample sample = DefaultObjectMapper.convertJsonStringToObject(
				"{\"name\":\"a\",\"at\":\"2026-12-21T10:15:30Z\",\"extra\":1}", Sample.class);

		assertThat(sample).isEqualTo(new Sample("a", Instant.parse("2026-12-21T10:15:30Z")));
	}

	@Test
	void readsGenericTypes() {
		List<Sample> samples = DefaultObjectMapper.convertJsonStringToObject(
				"[{\"name\":\"a\"},{\"name\":\"b\"}]", new TypeReference<List<Sample>>() { });

		assertThat(samples).extracting(Sample::getName).containsExactly("a", "b");
	}

	@Test
	void convertValue_mapToObject() {
		Sample sample = DefaultObjectMapper.convertValue(Map.of("name", "a"), Sample.class);

		assertThat(sample.getName()).isEqualTo("a");
	}

	@Test
	void malformedJson_throwsObjectParserException() {
		assertThatThrownBy(() -> DefaultObjectMapper.convertJsonStringToObject("{not json", Sample.class))
				.isInstanceOf(ObjectParserException.class)
				.satisfies(e -> assertThat(((ObjectParserException) e).getHttpStatus()).isEqualTo(500));
	}

	@Test
	void impossibleConversion_throwsObjectParserException() {
		assertThatThrownBy(() -> DefaultObjectMapper.convertValue("not-a-number", Integer.class))
				.isInstanceOf(ObjectParserException.class);
	}
}
