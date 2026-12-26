package com.springboard.config;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Seeds fleet-wide property defaults so services don't repeat them in {@code application.yaml}:
 * UTC everywhere, virtual threads on, {@code @Async} work drained on shutdown, and actuator health + Prometheus exposed with a
 * {@code service} tag on every meter.
 *
 * <p>The defaults are added last, at the lowest precedence, so anything a service sets in its
 * own config, environment or system properties wins. Each springboard module seeds only the
 * defaults for what it brings.
 *
 * <p>Registered through {@code META-INF/spring.factories}: the {@code .imports} file is for
 * auto-configurations only.
 */
public class SpringboardCoreDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String PROPERTY_SOURCE_NAME = "springboardCoreDefaults";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

		Map<String, Object> defaults = new LinkedHashMap<>();
		defaults.put("spring.jackson.time-zone", "UTC");
		defaults.put("spring.threads.virtual.enabled", true);
		// On shutdown, applicationTaskExecutor waits for running @Async work before pools close.
		defaults.put("spring.task.execution.shutdown.await-termination", true);
		defaults.put("spring.task.execution.shutdown.await-termination-period", "30s");
		defaults.put("management.endpoints.web.exposure.include", "health,info,prometheus");
		// Component details (db/redis/kafka up/down) stay out of unauthenticated responses.
		defaults.put("management.endpoint.health.show-details", "when-authorized");
		defaults.put("management.prometheus.metrics.export.enabled", true);
		defaults.put("management.metrics.tags.service", "${spring.application.name:unknown-service}");

		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
	}
}
