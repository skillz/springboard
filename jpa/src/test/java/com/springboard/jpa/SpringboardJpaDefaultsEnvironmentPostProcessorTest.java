package com.springboard.jpa;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

class SpringboardJpaDefaultsEnvironmentPostProcessorTest {

	private MockEnvironment process(Map<String, Object> serviceConfig) {
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("service", serviceConfig));
		new SpringboardJpaDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());
		return environment;
	}

	@Test
	void seedsDefaults_atLowestPrecedence() {
		MockEnvironment environment = process(Map.of());

		assertThat(environment.getPropertySources().stream().reduce((first, second) -> second).orElseThrow().getName())
				.isEqualTo(SpringboardJpaDefaultsEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
		assertThat(environment.getProperty("spring.jpa.open-in-view", Boolean.class)).isFalse();
		assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.jdbc.time_zone")).isEqualTo("UTC");
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.jdbc.batch_size", Integer.class)).isEqualTo(50);
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.order_inserts", Boolean.class)).isTrue();
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.order_updates", Boolean.class)).isTrue();
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.default_batch_fetch_size", Integer.class))
				.isEqualTo(16);
		assertThat(environment.getProperty("spring.datasource.hikari.keepalive-time", Long.class)).isEqualTo(120_000L);
		assertThat(environment.getProperty("spring.datasource.hikari.leak-detection-threshold"))
				.as("leak detection captures a stack trace on every borrow; off unless an environment turns it on")
				.isNull();
		assertThat(environment.getProperty(
				"management.metrics.distribution.percentiles-histogram.hikaricp.connections.acquire", Boolean.class))
				.isTrue();
		assertThat(environment.getProperty(
				"management.metrics.distribution.percentiles-histogram.hikaricp.connections.usage", Boolean.class))
				.isTrue();
	}

	@Test
	void hibernate_failsAPagedCollectionFetch_andPadsInLists() {
		MockEnvironment environment = process(Map.of());

		assertThat(environment.getProperty(
				"spring.jpa.properties.hibernate.query.fail_on_pagination_over_collection_fetch", Boolean.class))
				.as("paging a JOIN FETCH of a collection would load every row and page in memory")
				.isTrue();
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.query.in_clause_parameter_padding", Boolean.class))
				.as("one SQL string per power of two instead of one per list size")
				.isTrue();
	}

	@Test
	void connectionWaits_areShort_readerShorterThanWriter() {
		MockEnvironment environment = process(Map.of());

		assertThat(environment.getProperty("spring.datasource.hikari.connection-timeout", Long.class)).isEqualTo(5_000L);
		assertThat(environment.getProperty("springboard.datasource.reader.hikari.connection-timeout", Long.class))
				.isEqualTo(2_000L);
		assertThat(environment.getProperty("springboard.datasource.reader.hikari.validation-timeout", Long.class))
				.as("Hikari doesn't cap validation at the connection timeout")
				.isEqualTo(1_000L);
	}

	@Test
	void socketTimeouts_5MinOnTheWriter_30sOnTheReader_statementTimeoutOnTheReaderOnly() {
		MockEnvironment environment = process(Map.of());

		assertThat(environment.getProperty(
				"spring.datasource.hikari.data-source-properties.socketTimeout", Integer.class)).isEqualTo(300);
		assertThat(environment.getProperty(
				"springboard.datasource.reader.hikari.data-source-properties.socketTimeout", Integer.class)).isEqualTo(30);
		assertThat(environment.getProperty("springboard.datasource.reader.hikari.data-source-properties.options"))
				.isEqualTo("-c statement_timeout=25s");
		assertThat(environment.getProperty("spring.datasource.hikari.data-source-properties.options")).isNull();
	}

	@Test
	void serviceCanChangeTheConnectionWaits() {
		MockEnvironment environment = process(Map.of(
				"spring.datasource.hikari.connection-timeout", 10_000,
				"springboard.datasource.reader.hikari.connection-timeout", 1_000));

		assertThat(environment.getProperty("spring.datasource.hikari.connection-timeout", Long.class)).isEqualTo(10_000L);
		assertThat(environment.getProperty("springboard.datasource.reader.hikari.connection-timeout", Long.class))
				.isEqualTo(1_000L);
	}

	@Test
	void serviceCanChangeTheReaderSocketTimeout() {
		MockEnvironment environment = process(Map.of(
				"springboard.datasource.reader.hikari.data-source-properties.socketTimeout", 120));

		assertThat(environment.getProperty(
				"springboard.datasource.reader.hikari.data-source-properties.socketTimeout", Integer.class)).isEqualTo(120);
	}

	@Test
	void serviceConfigWins() {
		MockEnvironment environment = process(Map.of(
				"spring.jpa.hibernate.ddl-auto", "none",
				"spring.jpa.properties.hibernate.jdbc.batch_size", 100));

		assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("none");
		assertThat(environment.getProperty("spring.jpa.properties.hibernate.jdbc.batch_size", Integer.class))
				.isEqualTo(100);
	}
}
