package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.producer.Producer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.MicrometerConsumerListener;
import org.springframework.kafka.core.MicrometerProducerListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class SharedKafkaSchedulerTest {

	@Test
	void everyListenerFactoryBean_checksItsConsumersOnTheSharedScheduler_unlessItHasItsOwn() {
		KafkaTestContexts.runner().withUserConfiguration(ListenerFactories.class).run(context -> {
			TaskScheduler shared = context.getBean(SharedKafkaScheduler.class).scheduler();

			assertThat(context.getBean("kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory.class)
					.getContainerProperties().getScheduler()).isSameAs(shared);
			assertThat(context.getBean("ordersListenerFactory", ConcurrentKafkaListenerContainerFactory.class)
					.getContainerProperties().getScheduler()).isSameAs(shared);
			assertThat(context.getBean("ownSchedulerListenerFactory", ConcurrentKafkaListenerContainerFactory.class)
					.getContainerProperties().getScheduler()).isSameAs(context.getBean("ownScheduler"));
			assertThat(context.getBean(TaskScheduler.class)).isSameAs(context.getBean("ownScheduler"));
		});
	}

	@Test
	void everyClientFactory_hasOneMetricsListener_refreshingOnTheSharedScheduler() {
		KafkaTestContexts.runner().withUserConfiguration(ListenerFactories.class).run(context -> {
			DefaultKafkaConsumerFactory<?, ?> listenerConsumers = (DefaultKafkaConsumerFactory<?, ?>) context
					.getBean("ordersListenerFactory", ConcurrentKafkaListenerContainerFactory.class).getConsumerFactory();
			DefaultKafkaProducerFactory<?, ?> registryProducers = (DefaultKafkaProducerFactory<?, ?>) context
					.getBean(KafkaProducerRegistry.class)
					.register(KafkaProducerBuilder.<OrderMessage>builder().topic("orders")).getProducerFactory();
			DefaultKafkaConsumerFactory<?, ?> bootConsumers = context.getBean(DefaultKafkaConsumerFactory.class);
			DefaultKafkaProducerFactory<?, ?> bootProducers = context.getBean(DefaultKafkaProducerFactory.class);

			for (DefaultKafkaConsumerFactory<?, ?> factory : List.of(listenerConsumers, bootConsumers)) {
				assertThat(factory.getListeners()).singleElement().isInstanceOf(MicrometerConsumerListener.class)
						.extracting("scheduler").isNotNull();
			}
			for (DefaultKafkaProducerFactory<?, ?> factory : List.of(registryProducers, bootProducers)) {
				assertThat(factory.getListeners()).singleElement().isInstanceOf(MicrometerProducerListener.class)
						.extracting("scheduler").isNotNull();
			}

			try (Consumer<?, ?> consumer = listenerConsumers.createConsumer();
					Producer<?, ?> producer = registryProducers.createProducer()) {
				assertThat(context.getBean(MeterRegistry.class).find("kafka.consumer.connection.count").meters())
						.isNotEmpty();
				assertThat(context.getBean(MeterRegistry.class).find("kafka.producer.connection.count").meters())
						.isNotEmpty();
				assertThat(threadsNamed("micrometer-kafka-metrics")).isEmpty();
			}
		});
	}

	@Test
	void aServicesOwnMetricsListener_isLeftAlone() {
		KafkaTestContexts.runner().withUserConfiguration(OwnMetricsListener.class).run(context -> assertThat(context
				.getBean(DefaultKafkaConsumerFactory.class).getListeners())
				.anySatisfy(listener -> assertThat(listener).isInstanceOf(TaggedConsumerListener.class)));
	}

	@Test
	void jobs_runOnVirtualThreads_untilClosed() throws Exception {
		SharedKafkaScheduler sharedScheduler = new SharedKafkaScheduler(new SimpleMeterRegistry());
		List<Thread> runs = new CopyOnWriteArrayList<>();

		ScheduledFuture<?> job = sharedScheduler.scheduler().scheduleAtFixedRate(() -> runs.add(Thread.currentThread()),
				Duration.ofMillis(10));
		long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
		while (runs.size() < 3 && System.nanoTime() < deadline) {
			Thread.sleep(5);
		}
		sharedScheduler.close();

		assertThat(runs).hasSizeGreaterThanOrEqualTo(3).allMatch(Thread::isVirtual);
		assertThat(job.isCancelled()).isTrue();
	}

	@Test
	void closingTheContext_closesTheScheduler() throws Exception {
		AtomicInteger runs = new AtomicInteger();
		KafkaTestContexts.runner().run(context -> {
			context.getBean(SharedKafkaScheduler.class).scheduler().scheduleAtFixedRate(runs::incrementAndGet,
					Duration.ofMillis(10));
			long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
			while (runs.get() == 0 && System.nanoTime() < deadline) {
				Thread.sleep(5);
			}
		});
		int atClose = runs.get();

		Thread.sleep(200);

		assertThat(atClose).isPositive();
		assertThat(runs.get()).isLessThanOrEqualTo(atClose + 1);
	}

	private List<String> threadsNamed(String prefix) {
		return Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive).map(Thread::getName)
				.filter(name -> name.startsWith(prefix)).toList();
	}

	@Configuration(proxyBeanMethods = false)
	static class ListenerFactories {

		@Bean
		ConcurrentKafkaListenerContainerFactory<String, OrderMessage> ordersListenerFactory(
				KafkaListenerFactories factories) {
			return factories.create(KafkaConsumerBuilder.<OrderMessage>builder().groupId("orders")
					.clazz(OrderMessage.class));
		}

		@Bean
		ThreadPoolTaskScheduler ownScheduler() {
			return new ThreadPoolTaskScheduler();
		}

		@Bean
		ConcurrentKafkaListenerContainerFactory<String, OrderMessage> ownSchedulerListenerFactory(
				KafkaListenerFactories factories, ThreadPoolTaskScheduler ownScheduler) {
			ConcurrentKafkaListenerContainerFactory<String, OrderMessage> factory = factories.create(
					KafkaConsumerBuilder.<OrderMessage>builder().groupId("own").clazz(OrderMessage.class));
			factory.getContainerProperties().setScheduler(ownScheduler);
			return factory;
		}
	}

	static class TaggedConsumerListener<K, V> extends MicrometerConsumerListener<K, V> {
		TaggedConsumerListener(MeterRegistry meterRegistry) {
			super(meterRegistry, List.of(io.micrometer.core.instrument.Tag.of("team", "cashier")));
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class OwnMetricsListener {

		@Bean
		DefaultKafkaConsumerFactoryCustomizer taggedMetrics(MeterRegistry meterRegistry) {
			return factory -> factory.addListener(new TaggedConsumerListener<>(meterRegistry));
		}
	}
}
