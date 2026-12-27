package com.springboard.web;

import org.eclipse.jetty.server.handler.SizeLimitHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.util.unit.DataSize;
import org.springframework.web.context.annotation.RequestScope;
import org.springframework.web.filter.RequestContextFilter;

import com.springboard.config.SpringboardCoreAutoConfiguration;
import com.springboard.domain.BaseDto;
import com.springboard.utils.IdGenerator;
import com.springboard.web.context.RequestContext;
import com.springboard.web.interceptor.GlobalExceptionInterceptor;
import com.springboard.web.interceptor.RequestInterceptor;
import com.springboard.web.projection.ProjectionRequestBodyAdvice;
import com.springboard.web.projection.ProjectionResponseBodyAdvice;
import com.springboard.web.projection.ProjectionSupport;

/**
 * The servlet side of springboard: request context + MDC population, the standard error
 * envelope, response projections and endpoint logging. Active in any servlet web application
 * that has springboard-web on its classpath.
 */
@AutoConfiguration(after = SpringboardCoreAutoConfiguration.class, before = WebMvcAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SpringboardWebAutoConfiguration {

	static final int REQUEST_CONTEXT_FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 5;
	static final int REQUEST_INTERCEPTOR_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

	@Bean
	@RequestScope
	public RequestContext requestContext() {
		return new RequestContext();
	}

	/**
	 * Binds the request to the thread before {@link RequestInterceptor} runs: without it the
	 * request-scoped {@link RequestContext} can't be resolved from a servlet filter. Spring Boot
	 * registers its own {@code requestContextFilter} at a later order unless it finds this one, so
	 * this configuration runs before {@link WebMvcAutoConfiguration} and the request is bound once.
	 */
	@Bean
	public FilterRegistrationBean<RequestContextFilter> springboardRequestContextFilter() {
		FilterRegistrationBean<RequestContextFilter> registration = new FilterRegistrationBean<>(new RequestContextFilter());
		registration.setOrder(REQUEST_CONTEXT_FILTER_ORDER);
		return registration;
	}

	/** Runs ahead of every service filter, so RequestContext and MDC are filled before anything reads them. */
	@Bean
	public FilterRegistrationBean<RequestInterceptor> springboardRequestInterceptor(
			RequestContext requestContext, IdGenerator idGenerator) {
		FilterRegistrationBean<RequestInterceptor> registration =
				new FilterRegistrationBean<>(new RequestInterceptor(requestContext, idGenerator));
		registration.setOrder(REQUEST_INTERCEPTOR_ORDER);
		return registration;
	}

	@Bean
	public GlobalExceptionInterceptor globalExceptionInterceptor() {
		return new GlobalExceptionInterceptor();
	}

	@Bean
	public ProjectionRequestBodyAdvice projectionRequestBodyAdvice(RequestContext requestContext) {
		return new ProjectionRequestBodyAdvice(requestContext);
	}

	@Bean
	public ProjectionResponseBodyAdvice projectionResponseBodyAdvice(RequestContext requestContext) {
		return new ProjectionResponseBodyAdvice(requestContext);
	}

	/**
	 * Puts the projection filter on {@link BaseDto} through a mix-in on the HTTP mapper only, so
	 * other mappers (cache, messaging) serialize DTOs unfiltered. The passthrough provider makes
	 * a response without a projection serialize in full.
	 */
	@Bean
	public JsonMapperBuilderCustomizer springboardProjectionMapperCustomizer() {
		return builder -> builder
				.addMixIn(BaseDto.class, ProjectionSupport.ProjectionMixin.class)
				.filterProvider(ProjectionSupport.passthrough());
	}

	/**
	 * Answers a request body over {@code springboard.web.max-request-size} (default 2 MB) with a 413
	 * before any filter or Jackson sees it: a declared {@code Content-Length} over the limit is
	 * rejected at once, a chunked body as soon as reading passes it. Parsing JSON allocates several
	 * times the body's size, so without a cap a few large requests can take much of the heap.
	 */
	@Bean
	public JettyServerCustomizer springboardRequestSizeLimit(
			@Value("${springboard.web.max-request-size}") DataSize maxRequestSize) {
		return server -> server.insertHandler(new SizeLimitHandler(maxRequestSize.toBytes(), -1));
	}

	@Bean
	public APIEndpointLogger apiEndpointLogger() {
		return new APIEndpointLogger();
	}
}
