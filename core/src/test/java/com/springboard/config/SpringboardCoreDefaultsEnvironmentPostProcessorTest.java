package com.springboard.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.TimeZone;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

class SpringboardCoreDefaultsEnvironmentPostProcessorTest {

	private final TimeZone original = TimeZone.getDefault();

	@AfterEach
	void restoreTimeZone() {
		TimeZone.setDefault(original);
	}

	@Test
	void seedsDefaults_atLowestPrecedence() {
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("service",
				Map.of("management.endpoints.web.exposure.include", "health", "spring.application.name", "wallet")));

		new SpringboardCoreDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getPropertySources().stream().reduce((first, second) -> second).orElseThrow().getName())
				.isEqualTo(SpringboardCoreDefaultsEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
		assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
		assertThat(environment.getProperty("management.metrics.tags.service")).isEqualTo("wallet");
		assertThat(environment.getProperty("spring.jackson.time-zone")).isEqualTo("UTC");
		assertThat(TimeZone.getDefault().getID()).isEqualTo("UTC");
	}

	@Test
	void enablesVirtualThreads_byDefault() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardCoreDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("spring.threads.virtual.enabled", Boolean.class)).isTrue();
	}

	@Test
	void drainsAsyncWorkOnShutdown_byDefault() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardCoreDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("spring.task.execution.shutdown.await-termination", Boolean.class)).isTrue();
		assertThat(environment.getProperty("spring.task.execution.shutdown.await-termination-period")).isEqualTo("30s");
	}

	@Test
	void serviceCanTurnVirtualThreadsOff() {
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("service",
				Map.of("spring.threads.virtual.enabled", "false")));

		new SpringboardCoreDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("spring.threads.virtual.enabled", Boolean.class)).isFalse();
	}
}
