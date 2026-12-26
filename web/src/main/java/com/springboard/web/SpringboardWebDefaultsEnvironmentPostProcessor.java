package com.springboard.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lowest-precedence defaults for what springboard-web brings: the Swagger UI at {@code /docs}
 * with consistent behaviour across services, and a latency histogram for inbound HTTP so p95/p99
 * can be derived. A service's own config wins over all of them. To hide the docs in an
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

		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
	}
}
