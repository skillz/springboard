package com.springboard.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.mock.env.MockEnvironment;

class Log4j2SpringConfigTest {

	private final LoggingSystem loggingSystem = LoggingSystem.get(getClass().getClassLoader());

	@AfterEach
	void resetLogging() {
		loggingSystem.cleanUp();
	}

	@ParameterizedTest
	@CsvSource({ "prod, JsonConsole", "dev, JsonConsole", "local, PrettyConsole", "'', PrettyConsole" })
	void shippedConfig_routesRootLoggerByProfile(String profile, String expectedAppender) {
		MockEnvironment environment = new MockEnvironment();
		if (!profile.isEmpty()) {
			environment.setActiveProfiles(profile);
		}

		loggingSystem.beforeInitialize();
		loggingSystem.initialize(new LoggingInitializationContext(environment), null, null);

		LoggerContext context = (LoggerContext) LogManager.getContext(false);
		assertThat(context.getConfiguration().getConfigurationSource().getLocation()).endsWith("log4j2-spring.xml");
		assertThat(context.getConfiguration().getRootLogger().getAppenders().keySet()).isEqualTo(Set.of(expectedAppender));
	}
}
