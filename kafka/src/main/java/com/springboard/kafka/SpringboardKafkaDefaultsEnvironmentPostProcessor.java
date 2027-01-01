package com.springboard.kafka;

import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lowest-precedence {@code spring.kafka.*} defaults, so a service's yaml wins key by key and a
 * builder setting wins for one topic or consumer.
 *
 * <p>The send path fails fast: under virtual threads a broker that is down doesn't exhaust a pool,
 * it holds every request that sends. {@code send()} waits at most 5 s for metadata or buffer space
 * (Kafka: 60 s), a request times out after 10 s (30 s) and delivery gives up after 30 s (120 s).
 * Sends are durable and lightly batched, polls bring up to 500 records, Kafka's default (the container
 * commits synchronously once per poll, and a Kafka 4 broker holds each commit at least 5 ms, so 100
 * capped a consumer at about 14,000 records/s), and a new consumer group reads from the start of the
 * topic. Compression, the send buffer and the fetch wait keep Kafka's defaults: lz4 cost 130 KB of
 * garbage per batch on quiet topics, the buffer is kept on the heap after a backlog, and a
 * shorter fetch wait only made idle consumers ask more often. The send timer gets a latency histogram,
 * as {@code http.client.requests} does, so p99 can be derived across pods. The listener timer gets ten
 * fixed buckets instead: it is tagged per consumer, and a full histogram is about 70 series each.
 */
public class SpringboardKafkaDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String PROPERTY_SOURCE_NAME = "springboardKafkaDefaults";
	static final String LISTENER_BUCKETS = "5ms,10ms,25ms,50ms,100ms,250ms,500ms,1s,2500ms,10s";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, Map.ofEntries(
				Map.entry("spring.kafka.producer.acks", "all"),
				Map.entry("spring.kafka.producer.batch-size", "32KB"),
				Map.entry("spring.kafka.producer.properties.enable.idempotence", "true"),
				Map.entry("spring.kafka.producer.properties.linger.ms", "10"),
				Map.entry("spring.kafka.producer.properties.max.block.ms", "5000"),
				Map.entry("spring.kafka.producer.properties.request.timeout.ms", "10000"),
				Map.entry("spring.kafka.producer.properties.delivery.timeout.ms", "30000"),
				Map.entry("spring.kafka.consumer.auto-offset-reset", "earliest"),
				Map.entry("spring.kafka.consumer.max-poll-records", "500"),
				Map.entry("management.metrics.distribution.percentiles-histogram.spring.kafka.template", "true"),
				Map.entry("management.metrics.distribution.slo.spring.kafka.listener", LISTENER_BUCKETS))));
	}
}
