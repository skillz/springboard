package com.springboard.http;

import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lowest-precedence defaults for what springboard-http brings: a latency histogram on
 * {@code http.client.requests}, so p95/p99 of each upstream can be derived across pods. A service's
 * own config wins.
 */
public class SpringboardHttpDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String PROPERTY_SOURCE_NAME = "springboardHttpDefaults";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME,
				Map.of("management.metrics.distribution.percentiles-histogram.http.client.requests", true)));
	}
}
