package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

class SpringboardHttpDefaultsEnvironmentPostProcessorTest {

	private static final String HISTOGRAM = "management.metrics.distribution.percentiles-histogram.http.client.requests";

	@Test
	void clientLatency_getsAHistogram_byDefault() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardHttpDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty(HISTOGRAM)).isEqualTo("true");
		assertThat(environment.getPropertySources().stream().toList().getLast().getName())
				.isEqualTo(SpringboardHttpDefaultsEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
	}

	@Test
	void serviceConfigWins() {
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("service", Map.of(HISTOGRAM, false)));

		new SpringboardHttpDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty(HISTOGRAM)).isEqualTo("false");
	}
}
