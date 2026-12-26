package com.springboard.web.projection;

import java.util.List;
import java.util.Map;

import org.apache.commons.collections4.CollectionUtils;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractJacksonHttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import com.springboard.web.context.RequestContext;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ser.FilterProvider;

/**
 * Applies the per-request projection list (stashed by {@link ProjectionRequestBodyAdvice})
 * to outbound Jackson responses by emitting a {@link FilterProvider} as a write hint. The
 * Jackson-3 {@code AbstractJacksonHttpMessageConverter} picks it up via
 * {@code ObjectWriter.with(filterProvider)} and the mix-in registered on {@code BaseDto}
 * causes each DTO to be serialized through {@code SimpleBeanPropertyFilter.filterOutAllExcept}.
 *
 * <p>The hint key matches {@code JsonViewResponseBodyAdvice}'s idiom — the fully-qualified
 * class name of {@link FilterProvider} — which is exactly what
 * {@code AbstractJacksonHttpMessageConverter#writeInternal} looks up.
 *
 * <p>When no projections were stashed (the dominant path), {@code determineWriteHints}
 * returns {@code null}, the converter uses the mapper's default {@link ProjectionSupport#passthrough()}
 * provider, and DTOs serialize in full with effectively zero overhead.
 */
@ControllerAdvice
@RequiredArgsConstructor
public class ProjectionResponseBodyAdvice implements ResponseBodyAdvice<Object> {

	private final RequestContext requestContext;

	@Override
	public boolean supports(MethodParameter returnType,
			Class<? extends HttpMessageConverter<?>> converterType) {
		return AbstractJacksonHttpMessageConverter.class.isAssignableFrom(converterType);
	}

	@Override
	public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
			Class<? extends HttpMessageConverter<?>> selectedConverterType,
			ServerHttpRequest request, ServerHttpResponse response) {
		return body;
	}

	@Override
	public Map<String, Object> determineWriteHints(Object body, MethodParameter returnType,
			MediaType selectedContentType, Class<? extends HttpMessageConverter<?>> selectedConverterType) {
		List<String> projections = requestContext.getProjections();
		if (CollectionUtils.isEmpty(projections)) {
			return null;
		}
		return Map.of(FilterProvider.class.getName(), ProjectionSupport.includeOnly(projections));
	}
}
