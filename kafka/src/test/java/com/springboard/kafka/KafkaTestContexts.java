package com.springboard.kafka;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.kafka.autoconfigure.metrics.KafkaMetricsAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.springboard.utils.IdGenerator;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** A context with Boot's Kafka auto-configuration, springboard's, and the defaults a service would get. */
public final class KafkaTestContexts {

	private KafkaTestContexts() {
	}

	public static ApplicationContextRunner runner() {
		return new ApplicationContextRunner()
				.withInitializer(context -> new SpringboardKafkaDefaultsEnvironmentPostProcessor()
						.postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
				.withConfiguration(AutoConfigurations.of(KafkaMetricsAutoConfiguration.class,
						KafkaAutoConfiguration.class, SpringboardKafkaAutoConfiguration.class))
				.withUserConfiguration(Infrastructure.class)
				.withPropertyValues("spring.threads.virtual.enabled=true");
	}

	@Configuration(proxyBeanMethods = false)
	public static class Infrastructure {

		@Bean
		public MeterRegistry meterRegistry() {
			return new SimpleMeterRegistry();
		}

		@Bean
		public IdGenerator idGenerator() {
			return new IdGenerator();
		}
	}
}
