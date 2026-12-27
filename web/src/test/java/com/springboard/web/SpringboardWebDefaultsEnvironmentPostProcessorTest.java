package com.springboard.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

class SpringboardWebDefaultsEnvironmentPostProcessorTest {

	@Test
	void openApiSpec_isBuiltForOneLocaleOnly_byDefault() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardWebDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("springdoc.allowed-locales")).isEqualTo("en");
	}

	@Test
	void requestBody_isCappedAt2Mb_byDefault() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardWebDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("springboard.web.max-request-size")).isEqualTo("2MB");
	}

	@Test
	void jetty_admits10kRequestsAtOnce_andOutlastsTheLoadBalancersIdleTimeout() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardWebDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("server.jetty.threads.max")).isEqualTo("10000");
		assertThat(environment.getProperty("server.jetty.connection-idle-timeout")).isEqualTo("65s");
	}

	@Test
	void jettyThreadLimit_isLeftAlone_whenTheServiceTurnsVirtualThreadsOff() {
		MockEnvironment environment = new MockEnvironment().withProperty("spring.threads.virtual.enabled", "false");

		new SpringboardWebDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("server.jetty.threads.max")).isNull();
		assertThat(environment.getProperty("server.jetty.connection-idle-timeout")).isEqualTo("65s");
	}

	@Test
	void serviceConfigWins() {
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("service",
				Map.of("springdoc.allowed-locales", "en,fr", "springdoc.swagger-ui.path", "/swagger")));

		new SpringboardWebDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getProperty("springdoc.allowed-locales")).isEqualTo("en,fr");
		assertThat(environment.getProperty("springdoc.swagger-ui.path")).isEqualTo("/swagger");
		assertThat(environment.getPropertySources().stream().reduce((first, second) -> second).orElseThrow().getName())
				.isEqualTo(SpringboardWebDefaultsEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
	}
}
