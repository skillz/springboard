package com.springboard.web.projection;

import java.util.HashSet;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonFilter;

import tools.jackson.databind.ser.FilterProvider;
import tools.jackson.databind.ser.std.SimpleBeanPropertyFilter;
import tools.jackson.databind.ser.std.SimpleFilterProvider;

/**
 * Wire-level projection filtering for outbound Jackson responses.
 *
 * <p>Spring Boot 4 / Jackson 3 dropped support for {@code MappingJacksonValue}-wrapped responses
 * ({@code AbstractJacksonHttpMessageConverter} throws on it); the supported channel is a write
 * hint keyed by {@link FilterProvider}{@code .class.getName()}, supplied per-response from
 * {@code ResponseBodyAdvice.determineWriteHints(...)}. The converter applies it via
 * {@code ObjectWriter.with(filterProvider)} during serialization.
 *
 * <p>We deliberately do <b>not</b> annotate {@code BaseDto} with {@link JsonFilter} directly.
 * Doing so would taint every Jackson mapper that serializes a DTO (the Jackson-2
 * {@code DefaultObjectMapper}, the Redis codec built on top of it, Kafka serializers), forcing
 * each to register a no-op {@code FilterProvider} or fail with "unresolved filter id". Instead
 * we register {@link ProjectionMixin} as a Jackson mix-in on the Jackson-3 wire mapper only,
 * scoping the filter strictly to the HTTP serialization path. See
 * {@code SpringboardWebAutoConfiguration#springboardProjectionMapperCustomizer()}.
 */
public final class ProjectionSupport {

	/** Shared filter id; carried by {@link ProjectionMixin} and looked up by the wire mapper. */
	public static final String FILTER_ID = "springboardDtoProjection";

	private ProjectionSupport() {}

	/**
	 * Mix-in registered against {@code BaseDto} on the Jackson-3 wire mapper. The annotation
	 * is read by {@code JacksonAnnotationIntrospector#findFilterId} during serialization;
	 * concrete DTOs inherit the filter id without carrying the annotation themselves.
	 */
	@JsonFilter(FILTER_ID)
	public abstract static class ProjectionMixin {
	}

	/**
	 * Default {@link FilterProvider} registered on the wire mapper at startup. With
	 * {@code failOnUnknownId(false)} and no filter registered for {@link #FILTER_ID}, a
	 * {@code BaseDto} serializes in full — every property survives. This is the dominant
	 * "no projection requested" path; it must stay zero-overhead.
	 */
	public static FilterProvider passthrough() {
		return new SimpleFilterProvider().setFailOnUnknownId(false);
	}

	/**
	 * Per-request {@link FilterProvider} that keeps only the requested wire keys on every
	 * {@code BaseDto} in the payload. {@code filterOutAllExcept} matches on the serialized
	 * (i.e. {@code @JsonProperty}) name, so callers pass short keys — the same vocabulary
	 * carried by the request envelope's {@code "p"} array and by
	 * {@code RedisClient.getAllFromMap(key, cls, projections)}.
	 *
	 * <p>Honor-exactly: nothing is force-included. Unknown keys are silently ignored
	 * (lenient {@code filterOutAllExcept}). The returned provider is short-lived and only
	 * supplied as a write hint for a single response — not registered on the mapper.
	 */
	public static FilterProvider includeOnly(List<String> keys) {
		return new SimpleFilterProvider()
			.addFilter(FILTER_ID, SimpleBeanPropertyFilter.filterOutAllExcept(new HashSet<>(keys)))
			.setFailOnUnknownId(false);
	}
}
