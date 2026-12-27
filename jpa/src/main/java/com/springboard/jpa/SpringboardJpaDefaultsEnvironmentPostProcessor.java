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
 * <li>A paged query that {@code JOIN FETCH}es a collection fails instead of loading every row and
 * paging in memory.</li>
 * <li>{@code IN} lists padded to a power of two, so list sizes 1 to 1,000 share about 11 SQL strings in
 * Hibernate's plan cache and Postgres's prepared statements, instead of one string per size.</li>
 * <li>Hikari keepalive, and latency histograms for pool acquire and usage. No leak detection: it
 * captures a stack trace on every borrow.</li>
 * <li>Short waits for a pool connection: 5 s on the writer, 2 s on the reader (Hikari's own is 30 s).
 * Under virtual threads a request waiting for a connection holds one of Jetty's request slots, so a
 * long wait lets a slow or unreachable database, a replica above all, stall every other request. The
 * reader also validates an idle connection within 1 s: Hikari doesn't cap that check at the
 * connection timeout, so its 5 s default would hold a read 5 s on a hung replica.</li>
 * <li>Socket timeouts, so a database host that vanishes without resetting connections can't hang a
 * statement for good: 5 min on the writer, 30 s on the reader, plus a 25 s statement timeout on the
 * reader so a slow read stops on the replica too. Flyway migrations run without the socket timeout
 * ({@code SpringboardFlywayAutoConfiguration}), so a long migration is never cut off.</li>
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
		defaults.put("spring.jpa.properties.hibernate.query.fail_on_pagination_over_collection_fetch", true);
		defaults.put("spring.jpa.properties.hibernate.query.in_clause_parameter_padding", true);
		defaults.put("spring.datasource.hikari.keepalive-time", 120_000);
		defaults.put("spring.datasource.hikari.connection-timeout", 5_000);
		defaults.put("spring.datasource.hikari.data-source-properties.socketTimeout", 300);
		defaults.put("springboard.datasource.reader.hikari.connection-timeout", 2_000);
		defaults.put("springboard.datasource.reader.hikari.validation-timeout", 1_000);
		defaults.put("springboard.datasource.reader.hikari.data-source-properties.socketTimeout", 30);
		defaults.put("springboard.datasource.reader.hikari.data-source-properties.options", "-c statement_timeout=25s");
		defaults.put("management.metrics.distribution.percentiles-histogram.hikaricp.connections.acquire", true);
		defaults.put("management.metrics.distribution.percentiles-histogram.hikaricp.connections.usage", true);

		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
	}
}
