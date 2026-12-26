package com.springboard.web.projection;

import java.lang.reflect.Type;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdvice;

import com.springboard.web.context.RequestContext;
import com.springboard.data.BaseRequest;

import lombok.RequiredArgsConstructor;

/**
 * Captures the projection list out of any {@code @RequestBody BaseRequest} into the
 * request-scoped {@link RequestContext}, where {@link ProjectionResponseBodyAdvice}
 * reads it on the way out. This is the bridge that makes projection zero-wiring for
 * consumers: the controller doesn't have to call {@code requestContext.setProjections(...)}
 * itself.
 *
 * <p>{@code supports} returns {@code true} unconditionally and the actual type check
 * happens in {@code afterBodyRead}; the cost is one virtual call + one {@code instanceof}
 * per request body — sub-microsecond.
 */
@ControllerAdvice
@RequiredArgsConstructor
public class ProjectionRequestBodyAdvice implements RequestBodyAdvice {

	private final RequestContext requestContext;

	@Override
	public boolean supports(MethodParameter methodParameter, Type targetType,
			Class<? extends HttpMessageConverter<?>> converterType) {
		return true;
	}

	@Override
	public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage, MethodParameter parameter,
			Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
		return inputMessage;
	}

	@Override
	public Object afterBodyRead(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
			Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
		if (body instanceof BaseRequest<?, ?> req && req.getProjections() != null) {
			requestContext.setProjections(req.getProjections());
		}
		return body;
	}

	@Override
	public Object handleEmptyBody(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
			Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
		return body;
	}
}
