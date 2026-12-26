package com.springboard.jpa;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lowest-precedence defaults for what springboard-jpa brings. A service's own config wins.
 *
 * <ul>
 * <li>No open session in view: a connection is never held while the response is written.</li>
 * <li>Flyway owns the schema; Hibernate only validates it.</li>
 * <li>Timestamps stored in UTC; update batching and ordered statements; batch fetching against N+1.</li>
 * <li>Hikari keepalive, and latency histograms for pool acquire and usage. No leak detection: it
 * captures a stack trace on every borrow.</li>
 * <li>A 30 s socket timeout and a 25 s statement timeout on the reader only, so a hung replica can't
 * block a request forever and a slow read stops on the replica too. The writer has neither: long
 * migrations and batch writes must not be cut off.</li>
 * </ul>
 */
public class SpringboardJpaDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String PROPERTY_SOURCE_NAME = "springboardJpaDefaults";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		Map<String, Object> defaults = new LinkedHashMap<>();
		defaults.put("spring.jpa.open-in-view", false);
		defaults.put("spring.jpa.hibernate.ddl-auto", "validate");
		defaults.put("spring.jpa.properties.hibernate.jdbc.time_zone", "UTC");
		defaults.put("spring.jpa.properties.hibernate.jdbc.batch_size", 50);
		defaults.put("spring.jpa.properties.hibernate.order_inserts", true);
		defaults.put("spring.jpa.properties.hibernate.order_updates", true);
		defaults.put("spring.jpa.properties.hibernate.default_batch_fetch_size", 16);
		defaults.put("spring.datasource.hikari.keepalive-time", 120_000);
		defaults.put("springboard.datasource.reader.hikari.data-source-properties.socketTimeout", 30);
		defaults.put("springboard.datasource.reader.hikari.data-source-properties.options", "-c statement_timeout=25s");
		defaults.put("management.metrics.distribution.percentiles-histogram.hikaricp.connections.acquire", true);
		defaults.put("management.metrics.distribution.percentiles-histogram.hikaricp.connections.usage", true);

		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
	}
}
