package com.springboard.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lowest-precedence defaults for what springboard-web brings: the Swagger UI at {@code /docs}
 * with consistent behaviour across services, a latency histogram for inbound HTTP so p95/p99
 * can be derived, a 2 MB cap on a request body ({@code springboard.web.max-request-size}; a
 * service that takes uploads raises it), up to 10,000 requests in flight on virtual threads, and a
 * 65 s idle timeout on connections. A service's own config wins over all of them. To hide the docs in an
 * environment, set both {@code springdoc.api-docs.enabled=false} (the spec at {@code /v3/api-docs})
 * and {@code springdoc.swagger-ui.enabled=false} (the UI) there: the UI flag alone leaves the spec
 * served.
 */
public class SpringboardWebDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String PROPERTY_SOURCE_NAME = "springboardWebDefaults";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		Map<String, Object> defaults = new LinkedHashMap<>();
		defaults.put("springdoc.swagger-ui.path", "/docs");
		defaults.put("springdoc.swagger-ui.tags-sorter", "alpha");
		defaults.put("springdoc.swagger-ui.operations-sorter", "method");
		defaults.put("springdoc.swagger-ui.try-it-out-enabled", true);
		defaults.put("springdoc.swagger-ui.display-request-duration", true);
		defaults.put("springdoc.swagger-ui.persist-authorization", true);
		defaults.put("springdoc.swagger-ui.filter", true);
		defaults.put("springdoc.swagger-ui.deep-linking", true);
		defaults.put("springdoc.show-actuator", false);
		defaults.put("springdoc.paths-to-exclude", "/error");
		// springdoc builds and caches one spec per Accept-Language; one locale means one build.
		defaults.put("springdoc.allowed-locales", "en");
		defaults.put("management.metrics.distribution.percentiles-histogram.http.server.requests", true);
		defaults.put("springboard.web.max-request-size", "2MB");
		// On virtual threads this is a cap on requests in flight, not a pool; 200 throttles an I/O-bound pod.
		if (!Boolean.FALSE.equals(environment.getProperty("spring.threads.virtual.enabled", Boolean.class))) {
			defaults.put("server.jetty.threads.max", 10_000);
		}
		// Longer than the 60 s ALB idle timeout, so the load balancer never reuses a connection Jetty is closing.
		defaults.put("server.jetty.connection-idle-timeout", "65s");

		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
	}
}
