package com.springboard.utils;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.springboard.exception.ObjectParserException;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared Jackson 3 mapper for JSON outside Spring MVC: cache payloads, message bodies,
 * ad-hoc parsing. Null fields are omitted, unknown fields ignored, dates written as ISO-8601.
 * Failures surface as {@link ObjectParserException}.
 *
 * <p>Use the Spring-managed {@code JsonMapper} bean where one can be injected; this is for
 * code that has no bean to hand.
 */
public final class DefaultObjectMapper {

	private static final JsonMapper INSTANCE = JsonMapper.builder()
			.findAndAddModules()
			.changeDefaultPropertyInclusion(inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL))
			.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
			.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
			.build();

	private DefaultObjectMapper() {
	}

	/** Escape hatch for tree-model work ({@code readTree}, {@code ObjectNode}). */
	public static JsonMapper getInstance() {
		return INSTANCE;
	}

	public static String convertObjectToJsonString(Object object) {
		try {
			return INSTANCE.writeValueAsString(object);
		} catch (JacksonException e) {
			throw new ObjectParserException(e.getOriginalMessage(), e);
		}
	}

	public static <T> T convertJsonStringToObject(String value, Class<T> clazz) {
		try {
			return INSTANCE.readValue(value, clazz);
		} catch (JacksonException e) {
			throw new ObjectParserException(e.getOriginalMessage(), e);
		}
	}

	public static <T> T convertJsonStringToObject(String value, TypeReference<T> typeRef) {
		try {
			return INSTANCE.readValue(value, typeRef);
		} catch (JacksonException e) {
			throw new ObjectParserException(e.getOriginalMessage(), e);
		}
	}

	public static <R> R convertValue(Object value, Class<R> targetClass) {
		try {
			return INSTANCE.convertValue(value, targetClass);
		} catch (JacksonException | IllegalArgumentException e) {
			throw new ObjectParserException(e.getMessage(), e);
		}
	}

	public static <R> R convertValue(Object value, TypeReference<R> typeRef) {
		try {
			return INSTANCE.convertValue(value, typeRef);
		} catch (JacksonException | IllegalArgumentException e) {
			throw new ObjectParserException(e.getMessage(), e);
		}
	}
}
