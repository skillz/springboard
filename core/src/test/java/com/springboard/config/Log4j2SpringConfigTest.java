package com.springboard.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Layout;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.async.AsyncLoggerContext;
import org.apache.logging.log4j.core.async.AsyncQueueFullPolicy;
import org.apache.logging.log4j.core.async.AsyncQueueFullPolicyFactory;
import org.apache.logging.log4j.core.async.EventRoute;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.apache.logging.log4j.util.SortedArrayStringMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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

	@Test
	void jsonLine_carriesEachMdcEntryOnce() {
		MockEnvironment environment = new MockEnvironment();
		environment.setActiveProfiles("prod");
		loggingSystem.beforeInitialize();
		loggingSystem.initialize(new LoggingInitializationContext(environment), null, null);
		LoggerContext context = (LoggerContext) LogManager.getContext(false);
		Layout<?> layout = context.getConfiguration().getAppender("JsonConsole").getLayout();

		String line = new String(layout.toByteArray(Log4jLogEvent.newBuilder()
				.setLoggerName("test")
				.setLevel(Level.INFO)
				.setMessage(new SimpleMessage("hello"))
				.setContextData(new SortedArrayStringMap(Map.of("trace_id", "abc", "span_id", "def", "X-Req-Id", "r1")))
				.build()));

		assertThat(line).contains("\"trace_id\":\"abc\"", "\"span_id\":\"def\"", "\"X-Req-Id\":\"r1\"");
		assertThat(line.split("\"trace_id\"", -1)).hasSize(2);
		assertThat(line.split("\"span_id\"", -1)).hasSize(2);
	}

	@Test
	void asyncRingBuffer_holds256kEvents() {
		AsyncLoggerContext context = (AsyncLoggerContext) LogManager.getContext(false);

		assertThat(context.createRingBufferAdmin().getBufferSize()).isEqualTo(256 * 1024);
	}

	@Test
	void fullRingBuffer_dropsInfoAndBelow_butWaitsForWarnAndError() {
		AsyncQueueFullPolicy policy = AsyncQueueFullPolicyFactory.create();
		long notTheBackgroundThread = -1;

		assertThat(policy.getRoute(notTheBackgroundThread, Level.DEBUG)).isEqualTo(EventRoute.DISCARD);
		assertThat(policy.getRoute(notTheBackgroundThread, Level.INFO)).isEqualTo(EventRoute.DISCARD);
		assertThat(policy.getRoute(notTheBackgroundThread, Level.WARN)).isEqualTo(EventRoute.ENQUEUE);
		assertThat(policy.getRoute(notTheBackgroundThread, Level.ERROR)).isEqualTo(EventRoute.ENQUEUE);
	}
}
