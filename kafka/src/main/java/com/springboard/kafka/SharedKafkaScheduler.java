package com.springboard.kafka;

import java.util.List;

import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.MicrometerConsumerListener;
import org.springframework.kafka.core.MicrometerProducerListener;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * One scheduler for the periodic jobs that Spring Kafka and Micrometer otherwise give each consumer
 * and producer a platform thread for: the container's check that its consumer still polls (every
 * 30 s) and the refresh of each client's Kafka metrics (every 60 s). Its timer and each run are
 * virtual threads, so it holds no platform thread, and a slow run delays no other.
 *
 * <p>Not a {@link TaskScheduler} bean: one would replace Boot's scheduler for {@code @Scheduled},
 * and it would shut down on the context-closed event, before the web server and the listener
 * containers have stopped, so a producer created during a graceful shutdown would fail. It is closed
 * when this bean is destroyed instead.
 */
class SharedKafkaScheduler implements AutoCloseable {

	private final MeterRegistry meterRegistry;
	private final SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();

	SharedKafkaScheduler(MeterRegistry meterRegistry) {
		this.meterRegistry = meterRegistry;
		scheduler.setVirtualThreads(true);
		scheduler.setThreadNamePrefix("springboard-kafka-");
	}

	/** Containers built from these properties run their consumer check here; a scheduler already set stays. */
	void applyTo(ContainerProperties properties) {
		if (properties.getScheduler() == null) {
			properties.setScheduler(scheduler);
		}
	}

	/** Swaps the client-metrics listener Boot adds for one that refreshes on this scheduler. */
	<K, V> void applyTo(DefaultKafkaConsumerFactory<K, V> factory) {
		List<ConsumerFactory.Listener<K, V>> boots = factory.getListeners().stream()
				.filter(listener -> listener.getClass() == MicrometerConsumerListener.class).toList();
		if (!boots.isEmpty()) {
			boots.forEach(factory::removeListener);
			factory.addListener(new MicrometerConsumerListener<>(meterRegistry, scheduler));
		}
	}

	/** Swaps the client-metrics listener Boot adds for one that refreshes on this scheduler. */
	<K, V> void applyTo(DefaultKafkaProducerFactory<K, V> factory) {
		List<ProducerFactory.Listener<K, V>> boots = factory.getListeners().stream()
				.filter(listener -> listener.getClass() == MicrometerProducerListener.class).toList();
		if (!boots.isEmpty()) {
			boots.forEach(factory::removeListener);
			factory.addListener(new MicrometerProducerListener<>(meterRegistry, scheduler));
		}
	}

	TaskScheduler scheduler() {
		return scheduler;
	}

	@Override
	public void close() {
		scheduler.close();
	}
}
