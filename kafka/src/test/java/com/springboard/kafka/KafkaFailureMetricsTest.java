package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.mock.MockProducerFactory;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class KafkaFailureMetricsTest {

	private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
	private final ConsumerRecord<String, String> record = new ConsumerRecord<>("orders", 2, 9L, "k", "v");

	@Test
	void failedDelivery_isCounted_byTopicAttemptAndTheListenersException() {
		MetricsRetryListener listener = new MetricsRetryListener(registry, 4);

		listener.failedDelivery(record, new ListenerExecutionFailedException("wrapped", new IllegalStateException()), 1);
		listener.failedDelivery(record, new ListenerExecutionFailedException("wrapped", new IllegalStateException()), 2);
		listener.failedDelivery(record, new ListenerExecutionFailedException("wrapped", new IllegalStateException()), 2);

		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).tag("topic", "orders").tag("attempt", "2")
				.tag("exception", "IllegalStateException").counter().count()).isEqualTo(2.0);
		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).tag("attempt", "1").counter().count()).isEqualTo(1.0);
	}

	@Test
	void batchFailureNamingItsRecord_isTaggedWithTheListenersCause_notTheWrappers() {
		MetricsRetryListener listener = new MetricsRetryListener(registry, 4);
		Exception failure = new ListenerExecutionFailedException("wrapped",
				new BatchListenerFailedException("third failed", new IllegalStateException("db down"), record));

		listener.failedDelivery(record, failure, 1);

		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).counter().getId().getTag("exception"))
				.isEqualTo("IllegalStateException");
	}

	@Test
	void batchFailureNamingItsRecord_isNotCountedForTheWholeBatch_onlyWhenReportedForTheRecord() {
		MetricsRetryListener listener = new MetricsRetryListener(registry, 4);
		Exception failure = new ListenerExecutionFailedException("wrapped",
				new BatchListenerFailedException("third failed", new IllegalStateException(), record));

		listener.failedDelivery(batch(record, new ConsumerRecord<>("orders", 2, 10L, "k", "v")), failure, 1);

		assertThat(registry.find(MetricsRetryListener.METRIC_NAME).counter()).isNull();
	}

	@Test
	void batchFailingAsAWhole_countsEachRecordItHeld_perTopicAndAttempt() {
		MetricsRetryListener listener = new MetricsRetryListener(registry, 4);
		ConsumerRecords<String, String> batch = batch(record, new ConsumerRecord<>("orders", 2, 10L, "k", "v"),
				new ConsumerRecord<>("orders", 3, 4L, "k", "v"), new ConsumerRecord<>("refunds", 0, 1L, "k", "v"));
		Exception failure = new ListenerExecutionFailedException("wrapped", new IllegalStateException());

		listener.failedDelivery(batch, failure, 1);
		listener.failedDelivery(batch, failure, 2);

		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).tag("topic", "orders").tag("attempt", "1")
				.tag("exception", "IllegalStateException").counter().count()).isEqualTo(3.0);
		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).tag("topic", "orders").tag("attempt", "2")
				.counter().count()).isEqualTo(3.0);
		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).tag("topic", "refunds").tag("attempt", "1")
				.counter().count()).isEqualTo(1.0);
	}

	@Test
	void withRetries_aRecoveryIsNotCountedAgain() {
		MetricsRetryListener listener = new MetricsRetryListener(registry, 4);

		listener.failedDelivery(record, new IllegalStateException(), 4);
		listener.recovered(record, new IllegalStateException());

		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).counter().count()).isEqualTo(1.0);
	}

	@Test
	void withOneAttempt_eachRecoveryCountsTheDeliveryBeforeIt_failedOrNot() {
		MetricsRetryListener listener = new MetricsRetryListener(registry, 1);
		Exception failure = new ListenerExecutionFailedException("wrapped", new IllegalStateException());

		listener.recoveryFailed(record, failure, new IllegalStateException("dead-letter topic down"));
		listener.recovered(record, failure);

		assertThat(registry.get(MetricsRetryListener.METRIC_NAME).tag("attempt", "1")
				.tag("exception", "IllegalStateException").counter().count()).isEqualTo(2.0);
	}

	@Test
	void deadLetter_ofARecordABatchListenerNamed_isTaggedWithTheListenersCause() {
		MockProducer<String, String> producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
		CountingDeadLetterPublishingRecoverer recoverer = new CountingDeadLetterPublishingRecoverer(
				new KafkaTemplate<>(new MockProducerFactory<>(() -> producer)), registry);

		recoverer.accept(record, new ListenerExecutionFailedException("wrapped",
				new BatchListenerFailedException("named", new IllegalArgumentException(), record)));

		assertThat(registry.get(CountingDeadLetterPublishingRecoverer.METRIC_NAME).counter().getId().getTag("exception"))
				.isEqualTo("IllegalArgumentException");
	}

	@Test
	void deadLetter_publishedAndAcknowledged_isCountedOnce() {
		MockProducer<String, String> producer = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
		CountingDeadLetterPublishingRecoverer recoverer = new CountingDeadLetterPublishingRecoverer(
				new KafkaTemplate<>(new MockProducerFactory<>(() -> producer)), registry);

		recoverer.accept(record, new ListenerExecutionFailedException("wrapped", new IllegalArgumentException()));

		assertThat(producer.history()).singleElement().satisfies(sent -> {
			assertThat(sent.topic()).isEqualTo("orders-dlt");
			assertThat(sent.partition()).isEqualTo(2);
			assertThat(sent.headers().lastHeader("kafka_dlt-exception-fqcn")).isNotNull();
		});
		assertThat(registry.get(CountingDeadLetterPublishingRecoverer.METRIC_NAME).tag("topic", "orders")
				.tag("exception", "IllegalArgumentException").counter().count()).isEqualTo(1.0);
	}

	@Test
	void deadLetter_whosePublishFails_throws_andIsNotCounted() {
		MockProducer<String, String> producer = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
		CountingDeadLetterPublishingRecoverer recoverer = new CountingDeadLetterPublishingRecoverer(
				new KafkaTemplate<>(new MockProducerFactory<>(() -> producer)), registry);
		recoverer.setWaitForSendResultTimeout(java.time.Duration.ofSeconds(5));
		Thread.ofVirtual().start(() -> {
			while (producer.history().isEmpty()) {
				Thread.onSpinWait();
			}
			producer.errorNext(new org.apache.kafka.common.errors.TimeoutException("broker down"));
		});

		assertThatThrownBy(() -> recoverer.accept(record, new IllegalStateException())).isNotNull();
		assertThat(registry.find(CountingDeadLetterPublishingRecoverer.METRIC_NAME).counter()).isNull();
	}

	@Test
	void deadLetter_carriesTheBytesTheRecordArrivedWith_andNotTheInternalHeader() {
		MockProducer<Object, Object> producer = new MockProducer<>(true, null, anything(), anything());
		CountingDeadLetterPublishingRecoverer recoverer = new CountingDeadLetterPublishingRecoverer(
				new KafkaTemplate<>(new MockProducerFactory<>(() -> producer)), registry);
		byte[] received = "{\"data\":{},\"addedLater\":1}".getBytes(StandardCharsets.UTF_8);
		ConsumerRecord<String, Object> decoded = new ConsumerRecord<>("orders", 0, 1L, "k", new OrderMessage());
		decoded.headers().add(RawValueDeserializer.HEADER, received);

		recoverer.accept(decoded, new IllegalStateException());

		assertThat(producer.history()).singleElement().satisfies(sent -> {
			assertThat(sent.value()).isSameAs(received);
			assertThat(sent.headers().lastHeader(RawValueDeserializer.HEADER)).isNull();
		});
	}

	@Test
	void deadLetter_withoutTheReceivedBytes_sendsTheValueItHas() {
		MockProducer<Object, Object> producer = new MockProducer<>(true, null, anything(), anything());
		CountingDeadLetterPublishingRecoverer recoverer = new CountingDeadLetterPublishingRecoverer(
				new KafkaTemplate<>(new MockProducerFactory<>(() -> producer)), registry);

		recoverer.accept(record, new IllegalStateException());

		assertThat(producer.history()).singleElement().satisfies(sent -> assertThat(sent.value()).isEqualTo("v"));
	}

	@SafeVarargs
	private ConsumerRecords<String, String> batch(ConsumerRecord<String, String>... records) {
		Map<TopicPartition, List<ConsumerRecord<String, String>>> byPartition = new LinkedHashMap<>();
		for (ConsumerRecord<String, String> each : records) {
			byPartition.computeIfAbsent(new TopicPartition(each.topic(), each.partition()), tp -> new ArrayList<>()).add(each);
		}
		return new ConsumerRecords<>(byPartition, Map.of());
	}

	private Serializer<Object> anything() {
		return (topic, data) -> new byte[0];
	}
}
