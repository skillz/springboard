package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;

class SpringboardKafkaDefaultsEnvironmentPostProcessorTest {

	@Test
	void defaults_areTheLowestPrecedenceSource() {
		MockEnvironment environment = new MockEnvironment();

		new SpringboardKafkaDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

		assertThat(environment.getPropertySources().stream().toList().getLast().getName())
				.isEqualTo(SpringboardKafkaDefaultsEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
	}

	@Test
	void producerAndConsumer_getSpringboardsDefaults() {
		Map<String, Object> producer = KafkaConfigBuilder.of(bind(new MockEnvironment())).producer().build();
		Map<String, Object> consumer = KafkaConfigBuilder.of(bind(new MockEnvironment())).consumer().build();

		assertThat(producer).containsEntry("acks", "all")
				.containsEntry("batch.size", 32_768)
				.containsEntry("enable.idempotence", "true")
				.containsEntry("linger.ms", "10")
				.containsEntry("max.block.ms", "5000")
				.containsEntry("request.timeout.ms", "10000")
				.containsEntry("delivery.timeout.ms", "30000")
				.doesNotContainKeys("buffer.memory", "compression.type");
		assertThat(consumer).containsEntry("auto.offset.reset", "earliest")
				.containsEntry("max.poll.records", 500)
				.doesNotContainKey("fetch.max.wait.ms");
	}

	@Test
	void sendTimer_getsAPercentileHistogram_andTheListenerTimerTenFixedBuckets() {
		new ApplicationContextRunner()
				.withInitializer(context -> new SpringboardKafkaDefaultsEnvironmentPostProcessor()
						.postProcessEnvironment(context.getEnvironment(), new SpringApplication()))
				.withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
						SimpleMetricsExportAutoConfiguration.class))
				.run(context -> {
					MeterRegistry registry = context.getBean(MeterRegistry.class);
					Timer listener = Timer.builder("spring.kafka.listener").tag("name", "orders-0").register(registry);
					Timer template = Timer.builder("spring.kafka.template").tag("name", "orders").register(registry);
					listener.record(Duration.ofMillis(30));
					template.record(Duration.ofMillis(30));

					assertThat(listener.takeSnapshot().histogramCounts()).extracting(CountAtBucket::bucket)
							.containsExactly(Stream.of(5, 10, 25, 50, 100, 250, 500, 1000, 2500, 10000)
									.map(millis -> (double) TimeUnit.MILLISECONDS.toNanos(millis)).toArray(Double[]::new));
					assertThat(template.takeSnapshot().histogramCounts()).isEmpty();
					assertThat(context.getEnvironment().getProperty(
							"management.metrics.distribution.percentiles-histogram.spring.kafka.template")).isEqualTo("true");
					assertThat(context.getEnvironment().getProperty(
							"management.metrics.distribution.percentiles-histogram.spring.kafka.listener")).isNull();
				});
	}

	@Test
	void serviceYaml_winsKeyByKey_andKeepsTheOtherDefaults() {
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("service", Map.of(
				"spring.kafka.producer.properties.max.block.ms", "20000",
				"spring.kafka.producer.compression-type", "zstd",
				"spring.kafka.consumer.max-poll-records", "200")));

		KafkaProperties properties = bind(environment);
		Map<String, Object> producer = KafkaConfigBuilder.of(properties).producer().build();

		assertThat(producer).containsEntry("max.block.ms", "20000")
				.containsEntry("compression.type", "zstd")
				.containsEntry("delivery.timeout.ms", "30000")
				.containsEntry("linger.ms", "10");
		assertThat(KafkaConfigBuilder.of(properties).consumer().build()).containsEntry("max.poll.records", 200);
	}

	private KafkaProperties bind(MockEnvironment environment) {
		new SpringboardKafkaDefaultsEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());
		return Binder.get(environment).bind("spring.kafka", KafkaProperties.class).orElseGet(KafkaProperties::new);
	}
}
