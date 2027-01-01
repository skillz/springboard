package com.springboard.kafka.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.exception.GlobalErrorCode;
import com.springboard.exception.SpringboardException;
import com.springboard.kafka.KafkaConsumerBuilder;
import com.springboard.kafka.KafkaListenerFactories;
import com.springboard.kafka.KafkaProducerBuilder;
import com.springboard.kafka.KafkaProducerRegistry;
import com.springboard.kafka.KafkaTestContexts;
import com.springboard.kafka.OrderMessage;
import com.springboard.utils.DefaultObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.ConstraintViolationException;

/**
 * springboard-kafka against a real broker: a service's producer and {@code @KafkaListener}, wired
 * as the docs show. Retries are shortened to 100 ms, 200 ms, 400 ms so a failing record reaches its
 * dead-letter topic in under a second.
 */
@Testcontainers(disabledWithoutDocker = true)
class KafkaBrokerIntegrationTest {

	private static final Duration WAIT = Duration.ofSeconds(30);

	private final String topic = TestKafka.uniqueName("orders");
	private final String group = TestKafka.uniqueName("cashier");

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void message_andContextHeaders_travelFromProducerToListener() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			KafkaTemplate<String, OrderMessage> orders = orders(context.getBean(KafkaProducerRegistry.class));
			OrderMessage sent = order("o-1", "123456789012345678.90");

			MDC.put("X-Req-Id", "req-1");
			MDC.put("X-User-Id", "42");
			MDC.put("X-Platform", "ios");
			orders.sendDefault("o-1", sent).get(10, TimeUnit.SECONDS);
			MDC.clear();
			orders.sendDefault("o-2", order("o-2", "1.50")).get(10, TimeUnit.SECONDS);

			Recorder.Delivery first = recorder.deliveries().poll(30, TimeUnit.SECONDS);
			assertThat(first.message()).isEqualTo(sent);
			assertThat(first.message().getData().getAmount()).hasToString("123456789012345678.90");
			assertThat(first.mdc()).containsEntry("X-Req-Id", "req-1").containsEntry("X-User-Id", "42")
					.containsEntry("X-Platform", "ios");
			assertThat(first.virtualThread()).isTrue();

			Recorder.Delivery second = recorder.deliveries().poll(30, TimeUnit.SECONDS);
			assertThat(second.mdc().get("X-Req-Id")).isNotBlank().isNotEqualTo("req-1").hasSize(26);
			assertThat(second.mdc()).doesNotContainKeys("X-User-Id", "X-Platform");
		});
	}

	@Test
	void runningConsumersAndProducer_startNoSchedulerOrMetricsThreadOfTheirOwn() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class).withPropertyValues("spring.kafka.listener.concurrency=3").run(context -> {
			orders(context.getBean(KafkaProducerRegistry.class)).sendDefault("o-1", order("o-1", "1"))
					.get(10, TimeUnit.SECONDS);

			assertThat(context.getBean(Recorder.class).deliveries().poll(30, TimeUnit.SECONDS)).isNotNull();
			assertThat(Thread.getAllStackTraces().keySet()).extracting(Thread::getName)
					.noneMatch(name -> name.startsWith("ThreadPoolTaskScheduler") || name.startsWith("micrometer-kafka-metrics"));
			assertThat(context.getBean(MeterRegistry.class).find("kafka.consumer.fetch.manager.records.consumed.total")
					.meters()).hasSizeGreaterThanOrEqualTo(3);
		});
	}

	@Test
	void failingListener_isRetried_andSucceeds_withoutDeadLetter() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			recorder.failWith((message, attempt) -> attempt <= 2 ? new IllegalStateException("db insert failed") : null);

			MDC.put("X-Req-Id", "req-retry");
			orders(context.getBean(KafkaProducerRegistry.class)).sendDefault("o-1", order("o-1", "5")).get(10, TimeUnit.SECONDS);

			await().atMost(WAIT).until(() -> recorder.handled().size() == 1);
			assertThat(recorder.count()).isEqualTo(3);
			assertThat(recorder.deliveries()).allSatisfy(delivery -> assertThat(delivery.mdc()).containsEntry("X-Req-Id", "req-retry"));
			MeterRegistry meters = context.getBean(MeterRegistry.class);
			assertThat(meters.get("springboard.kafka.retry.attempts").tag("topic", topic)
					.tag("exception", "IllegalStateException").counters()).hasSize(2);
			assertThat(meters.find("springboard.kafka.dlt.records").counter()).isNull();
			assertThat(TestKafka.readAll(topic + "-dlt", Duration.ofSeconds(1))).isEmpty();
			await().atMost(WAIT).until(() -> TestKafka.committedOffset(group, topic) == 1);
		});
	}

	@Test
	void listenerThatKeepsFailing_isDeadLettered_afterFourDeliveries_andCommitted() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			recorder.failWith((message, attempt) -> new IllegalStateException("db down"));
			OrderMessage sent = order("o-1", "9.99");

			MDC.put("X-Req-Id", "req-dlt");
			orders(context.getBean(KafkaProducerRegistry.class)).sendDefault("o-1", sent).get(10, TimeUnit.SECONDS);

			ConsumerRecord<String, byte[]> dead = await().atMost(WAIT)
					.until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)), records -> !records.isEmpty())
					.getFirst();
			assertThat(recorder.count()).isEqualTo(4);
			assertThat(dead.key()).isEqualTo("o-1");
			assertThat(header(dead, "kafka_dlt-exception-fqcn")).contains("ListenerExecutionFailedException");
			assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).isEqualTo(IllegalStateException.class.getName());
			assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo(topic);
			assertThat(header(dead, "X-Req-Id")).isEqualTo("req-dlt");
			assertThat(header(dead, "__TypeId__")).isEqualTo(OrderMessage.class.getName());
			assertThat(new String(dead.value(), StandardCharsets.UTF_8)).contains("\"orderId\":\"o-1\"");
			assertThat(context.getBean(MeterRegistry.class).get("springboard.kafka.dlt.records").tag("topic", topic)
					.tag("exception", "IllegalStateException").counter().count()).isEqualTo(1.0);
			await().atMost(WAIT).until(() -> TestKafka.committedOffset(group, topic) == 1);
		});
	}

	@Test
	void validationFailure_skipsTheRetries_butAClientErrorIsRetried() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			recorder.failWith((message, attempt) -> "conflict".equals(message.getData().getOrderId())
					? new Conflict()
					: new ConstraintViolationException("amount must be positive", Set.of()));
			KafkaTemplate<String, OrderMessage> orders = orders(context.getBean(KafkaProducerRegistry.class));

			orders.sendDefault("a", order("invalid", "-1")).get(10, TimeUnit.SECONDS);
			await().atMost(WAIT).until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)).size() == 1);
			assertThat(recorder.count()).isEqualTo(1);

			orders.sendDefault("b", order("conflict", "1")).get(10, TimeUnit.SECONDS);
			await().atMost(WAIT).until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)).size() == 2);
			assertThat(recorder.count()).isEqualTo(1 + 4);
		});
	}

	@Test
	void deadLetter_isTheExactBytesThatArrived_fieldsTheConsumerDoesNotKnowIncluded() throws Exception {
		TestKafka.createTopics(true, topic);
		byte[] sent = "{\"data\":{\"orderId\":\"o-1\",\"amount\":1,\"addedLater\":true},\"futureField\":\"keep-me\"}"
				.getBytes(StandardCharsets.UTF_8);
		runner(RecordListener.class).run(context -> {
			context.getBean(Recorder.class).failWith((message, attempt) -> new IllegalStateException("always"));

			sendRaw(new ProducerRecord<>(topic, "o-1", sent), OrderMessage.class.getName());

			ConsumerRecord<String, byte[]> dead = await().atMost(WAIT)
					.until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)), records -> !records.isEmpty())
					.getFirst();
			assertThat(dead.value()).isEqualTo(sent);
			assertThat(header(dead, "__TypeId__")).isEqualTo(OrderMessage.class.getName());
			assertThat(dead.headers().lastHeader("springboard_raw_value")).isNull();
		});
	}

	@Test
	void recordThatCannotBeRead_isDeadLetteredOnce_asTheBytesThatArrived() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			try (KafkaProducer<String, byte[]> raw = new KafkaProducer<>(Map.of(
					ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, TestKafka.bootstrapServers()), new StringSerializer(),
					new ByteArraySerializer())) {
				raw.send(new ProducerRecord<>(topic, "poison", "hello".getBytes(StandardCharsets.UTF_8))).get(10, TimeUnit.SECONDS);
			}
			orders(context.getBean(KafkaProducerRegistry.class)).sendDefault("o-1", order("o-1", "1")).get(10, TimeUnit.SECONDS);

			await().atMost(WAIT).until(() -> recorder.handled().size() == 1);
			List<ConsumerRecord<String, byte[]>> dead = TestKafka.readAll(topic + "-dlt", Duration.ofSeconds(1));
			assertThat(dead).singleElement().satisfies(record -> {
				assertThat(record.value()).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
				assertThat(header(record, "kafka_dlt-exception-fqcn")).contains("DeserializationException");
				// Sent without one: the error handler minted it into MDC, and the dead-letter send carried it.
				assertThat(header(record, "X-Req-Id")).hasSize(26);
			});
			assertThat(recorder.count()).isEqualTo(1);
		});
	}

	@Test
	void batchListener_deadLettersTheFailedRecord_andHandlesTheRest() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(BatchListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			recorder.failWith((message, attempt) -> "bad".equals(message.getData().getOrderId())
					? new IllegalStateException("bad record") : null);
			KafkaTemplate<String, OrderMessage> orders = orders(context.getBean(KafkaProducerRegistry.class));

			orders.sendDefault("1", order("first", "1"));
			orders.sendDefault("2", order("bad", "2"));
			orders.sendDefault("3", order("third", "3")).get(10, TimeUnit.SECONDS);

			await().atMost(WAIT).until(() -> recorder.handled().stream().map(m -> m.getData().getOrderId())
					.toList().containsAll(List.of("first", "third")));
			List<ConsumerRecord<String, byte[]>> dead = await().atMost(WAIT)
					.until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)), records -> !records.isEmpty());
			assertThat(dead).singleElement().satisfies(record -> assertThat(record.key()).isEqualTo("2"));
			assertThat(recorder.handled().stream().filter(m -> "first".equals(m.getData().getOrderId()))).hasSize(1);
		});
	}

	@Test
	void batchListener_failingWithoutAnIndex_retriesTheBatch_thenDeadLettersEachRecord() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(BatchListener.class).withPropertyValues("springboard.kafka.consumer.retry.max-attempts=2").run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			BatchListener.failWholeBatch(context, new IllegalStateException("downstream down"));
			KafkaTemplate<String, OrderMessage> orders = orders(context.getBean(KafkaProducerRegistry.class));

			orders.sendDefault("1", order("first", "1"));
			orders.sendDefault("2", order("second", "2")).get(10, TimeUnit.SECONDS);

			List<ConsumerRecord<String, byte[]>> dead = await().atMost(WAIT)
					.until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)), records -> records.size() >= 2);
			assertThat(dead).extracting(ConsumerRecord::key).containsExactlyInAnyOrder("1", "2");
			assertThat(recorder.handled()).isEmpty();
			await().atMost(WAIT).until(() -> TestKafka.committedOffset(group, topic) == 2);
		});
	}

	@Test
	void batchWithAnUnreadableRecord_plainLoopListener_handlesEachReadableRecordOnce_andDeadLettersOnlyTheBadOne()
			throws Exception {
		TestKafka.createTopics(true, topic);
		// Sent before the listener starts, on one key, so all three arrive in one poll.
		sendRaw(new ProducerRecord<>(topic, "k", json(order("first", "1"))), OrderMessage.class.getName());
		sendRaw(new ProducerRecord<>(topic, "k", "{not json".getBytes(StandardCharsets.UTF_8)), OrderMessage.class.getName());
		sendRaw(new ProducerRecord<>(topic, "k", json(order("third", "3"))), OrderMessage.class.getName());
		runner(PlainLoopBatchListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);

			await().atMost(WAIT).until(() -> recorder.handled().size() >= 2);
			List<ConsumerRecord<String, byte[]>> dead = await().atMost(WAIT)
					.until(() -> TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)), records -> !records.isEmpty());
			await().atMost(WAIT).until(() -> TestKafka.committedOffset(group, topic) == 3);
			assertThat(recorder.handled()).extracting(message -> message.getData().getOrderId())
					.containsExactly("first", "third");
			assertThat(dead).singleElement().satisfies(record -> {
				assertThat(record.value()).asString(StandardCharsets.UTF_8).isEqualTo("{not json");
				assertThat(header(record, "kafka_dlt-exception-cause-fqcn")).contains("DeserializationException");
			});
		});
	}

	@Test
	void batchWithAnUnreadableRecord_listenerNamingItsFailedRecord_deadLettersOnlyThatOneAndTheUnreadableOne()
			throws Exception {
		TestKafka.createTopics(true, topic);
		// Sent before the listener starts, on one key, so all five arrive in one poll.
		sendRaw(new ProducerRecord<>(topic, "k", json(order("first", "1"))), OrderMessage.class.getName());
		sendRaw(new ProducerRecord<>(topic, "k", json(order("bad", "2"))), OrderMessage.class.getName());
		sendRaw(new ProducerRecord<>(topic, "k", json(order("third", "3"))), OrderMessage.class.getName());
		sendRaw(new ProducerRecord<>(topic, "k", "{not json".getBytes(StandardCharsets.UTF_8)), OrderMessage.class.getName());
		sendRaw(new ProducerRecord<>(topic, "k", json(order("fifth", "5"))), OrderMessage.class.getName());
		runner(BadOrderBatchListener.class).run(context -> {
			Recorder recorder = context.getBean(Recorder.class);

			await().atMost(WAIT).until(() -> TestKafka.committedOffset(group, topic) == 5);
			assertThat(recorder.handled()).extracting(message -> message.getData().getOrderId())
					.containsExactly("first", "third", "fifth");
			assertThat(TestKafka.readAll(topic + "-dlt", Duration.ofSeconds(1)))
					.extracting(record -> new String(record.value(), StandardCharsets.UTF_8))
					.satisfiesExactlyInAnyOrder(value -> assertThat(value).contains("\"bad\""),
							value -> assertThat(value).isEqualTo("{not json"));
			MeterRegistry meters = context.getBean(MeterRegistry.class);
			assertThat(meters.get("springboard.kafka.dlt.records").tag("topic", topic).counters())
					.extracting(counter -> counter.getId().getTag("exception"))
					.containsExactlyInAnyOrder("IllegalStateException", "DeserializationException");
			assertThat(meters.get("springboard.kafka.retry.attempts").tag("topic", topic).counters())
					.extracting(counter -> counter.getId().getTag("exception"))
					.containsOnly("IllegalStateException", "DeserializationException");
			assertThat(meters.get("springboard.kafka.retry.attempts").tag("topic", topic)
					.tag("exception", "IllegalStateException").counters()).hasSize(4);
		});
	}

	@Test
	void listenerSendingOnTheHeadersItReceived_doesNotSendTheReceivedValueAsAHeader() throws Exception {
		TestKafka.createTopics(true, topic, topic + "-shipments");
		runner(ForwardingListener.class).run(context -> {
			ProducerRecord<String, OrderMessage> sent = new ProducerRecord<>(topic, "o-1", order("o-1", "1"));
			sent.headers().add("trace", "t-1".getBytes(StandardCharsets.UTF_8));
			orders(context.getBean(KafkaProducerRegistry.class)).send(sent).get(10, TimeUnit.SECONDS);

			List<ConsumerRecord<String, byte[]>> forwarded = await().atMost(WAIT)
					.until(() -> TestKafka.readAll(topic + "-shipments", Duration.ofMillis(500)), records -> !records.isEmpty());
			assertThat(forwarded).singleElement().satisfies(record -> {
				assertThat(header(record, "trace")).isEqualTo("t-1");
				assertThat(record.headers().lastHeader("springboard_raw_value")).isNull();
			});
		});
	}

	@Test
	void springJsonSettingInYaml_doesNotStopTheListener() throws Exception {
		TestKafka.createTopics(true, topic);
		runner(RecordListener.class)
				.withPropertyValues("spring.kafka.consumer.properties.spring.json.trusted.packages=com.springboard.kafka")
				.run(context -> {
					orders(context.getBean(KafkaProducerRegistry.class)).sendDefault("o-1", order("o-1", "1"))
							.get(10, TimeUnit.SECONDS);

					await().atMost(WAIT).until(() -> context.getBean(Recorder.class).handled().size() == 1);
				});
	}

	@Test
	void deadLetterPublishThatFails_isRetried_soTheRecordIsNeverLost() throws Exception {
		assumeFalse(TestKafka.autoCreatesTopics(), "needs a broker that doesn't auto-create the -dlt topic");
		TestKafka.createTopics(false, topic);
		runner(RecordListener.class).withPropertyValues("spring.kafka.producer.properties.max.block.ms=500").run(context -> {
			Recorder recorder = context.getBean(Recorder.class);
			recorder.failWith((message, attempt) -> new IllegalStateException("always"));

			orders(context.getBean(KafkaProducerRegistry.class)).sendDefault("o-1", order("o-1", "1")).get(10, TimeUnit.SECONDS);

			await().atMost(WAIT).until(() -> recorder.count() > 4);
			assertThat(TestKafka.committedOffset(group, topic)).isLessThan(1);
			TestKafka.createTopics(false, topic + "-dlt");
			await().atMost(WAIT).until(() -> !TestKafka.readAll(topic + "-dlt", Duration.ofMillis(500)).isEmpty());
			await().atMost(WAIT).until(() -> TestKafka.committedOffset(group, topic) == 1);
		});
	}

	private ApplicationContextRunner runner(Class<?> listener) {
		return KafkaTestContexts.runner()
				.withUserConfiguration(listener)
				.withPropertyValues("spring.kafka.bootstrap-servers=" + TestKafka.bootstrapServers(),
						"it.topic=" + topic, "it.group=" + group,
						"springboard.kafka.consumer.retry.initial-interval=100ms");
	}

	private KafkaTemplate<String, OrderMessage> orders(KafkaProducerRegistry registry) {
		return registry.register(KafkaProducerBuilder.<OrderMessage>builder().topic(topic));
	}

	private OrderMessage order(String id, String amount) {
		return OrderMessage.builder().data(new OrderMessage.Order(id, new BigDecimal(amount))).requestId("payload-req")
				.userId(7L).build();
	}

	private String header(ConsumerRecord<?, ?> record, String key) {
		return new String(record.headers().lastHeader(key).value(), StandardCharsets.UTF_8);
	}

	private void sendRaw(ProducerRecord<String, byte[]> record, String typeId) throws Exception {
		record.headers().add("__TypeId__", typeId.getBytes(StandardCharsets.UTF_8));
		try (KafkaProducer<String, byte[]> raw = new KafkaProducer<>(Map.of(
				ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, TestKafka.bootstrapServers()), new StringSerializer(),
				new ByteArraySerializer())) {
			raw.send(record).get(10, TimeUnit.SECONDS);
		}
	}

	private byte[] json(OrderMessage message) {
		return DefaultObjectMapper.getInstance().writeValueAsBytes(message);
	}

	/** A lock that was busy (as springboard-redis's LockAcquireException): worth retrying. */
	private static final class Conflict extends SpringboardException {
		Conflict() {
			super(409, GlobalErrorCode.INTERNAL_ERROR, "busy");
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class RecordListener {

		@Bean
		Recorder recorder() {
			return new Recorder();
		}

		@Bean
		ConcurrentKafkaListenerContainerFactory<String, OrderMessage> ordersListenerFactory(
				KafkaListenerFactories kafkaListenerFactories, Environment environment) {
			return kafkaListenerFactories.create(KafkaConsumerBuilder.<OrderMessage>builder()
					.groupId(environment.getProperty("it.group")).clazz(OrderMessage.class));
		}

		@Bean
		Listener listener(Recorder recorder) {
			return new Listener(recorder);
		}

		record Listener(Recorder recorder) {
			@KafkaListener(topics = "${it.topic}", containerFactory = "ordersListenerFactory")
			void onOrder(OrderMessage message) {
				recorder.deliver(message);
			}
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class PlainLoopBatchListener {

		@Bean
		Recorder recorder() {
			return new Recorder();
		}

		@Bean
		ConcurrentKafkaListenerContainerFactory<String, OrderMessage> ordersBatchFactory(
				KafkaListenerFactories kafkaListenerFactories, Environment environment) {
			return kafkaListenerFactories.create(KafkaConsumerBuilder.<OrderMessage>builder()
					.groupId(environment.getProperty("it.group")).clazz(OrderMessage.class).batchListener(true));
		}

		@Bean
		Listener listener(Recorder recorder) {
			return new Listener(recorder);
		}

		/** Written the way most batch listeners are: a plain loop, no per-record error handling. */
		record Listener(Recorder recorder) {
			@KafkaListener(topics = "${it.topic}", containerFactory = "ordersBatchFactory")
			void onOrders(List<OrderMessage> messages) {
				for (OrderMessage message : messages) {
					recorder.deliver(message);
				}
			}
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class BatchListener {

		@Bean
		Recorder recorder() {
			return new Recorder();
		}

		@Bean
		ConcurrentKafkaListenerContainerFactory<String, OrderMessage> ordersBatchFactory(
				KafkaListenerFactories kafkaListenerFactories, Environment environment) {
			return kafkaListenerFactories.create(KafkaConsumerBuilder.<OrderMessage>builder()
					.groupId(environment.getProperty("it.group")).clazz(OrderMessage.class).batchListener(true));
		}

		static void failWholeBatch(ApplicationContext context, RuntimeException failure) {
			context.getBean(Listener.class).wholeBatchFailure().set(failure);
		}

		@Bean
		Listener listener(Recorder recorder) {
			return new Listener(recorder, new AtomicReference<>());
		}

		record Listener(Recorder recorder, AtomicReference<RuntimeException> wholeBatchFailure) {
			@KafkaListener(topics = "${it.topic}", containerFactory = "ordersBatchFactory")
			void onOrders(List<OrderMessage> messages) {
				if (wholeBatchFailure.get() != null) {
					throw wholeBatchFailure.get();
				}
				for (int i = 0; i < messages.size(); i++) {
					try {
						recorder.deliver(messages.get(i));
					} catch (RuntimeException e) {
						throw new BatchListenerFailedException("order failed", e, i);
					}
				}
			}
		}
	}

	/** A batch listener whose "bad" order always fails, from the first poll on. */
	@Configuration(proxyBeanMethods = false)
	static class BadOrderBatchListener extends BatchListener {

		@Override
		@Bean
		Recorder recorder() {
			Recorder recorder = new Recorder();
			recorder.failWith((message, attempt) -> "bad".equals(message.getData().getOrderId())
					? new IllegalStateException("bad record") : null);
			return recorder;
		}
	}

	/** Sends each order on to {@code <topic>-shipments} with the headers it arrived with. */
	@Configuration(proxyBeanMethods = false)
	static class ForwardingListener {

		@Bean
		ConcurrentKafkaListenerContainerFactory<String, OrderMessage> ordersListenerFactory(
				KafkaListenerFactories kafkaListenerFactories, Environment environment) {
			return kafkaListenerFactories.create(KafkaConsumerBuilder.<OrderMessage>builder()
					.groupId(environment.getProperty("it.group")).clazz(OrderMessage.class));
		}

		@Bean
		Listener listener(KafkaProducerRegistry registry, Environment environment) {
			return new Listener(registry.register(KafkaProducerBuilder.<OrderMessage>builder()
					.topic(environment.getProperty("it.topic") + "-shipments")));
		}

		record Listener(KafkaTemplate<String, OrderMessage> shipments) {
			@KafkaListener(topics = "${it.topic}", containerFactory = "ordersListenerFactory")
			void onOrder(ConsumerRecord<String, OrderMessage> record) {
				shipments.send(new ProducerRecord<>(shipments.getDefaultTopic(), null, record.key(), record.value(),
						record.headers()));
			}
		}
	}
}
