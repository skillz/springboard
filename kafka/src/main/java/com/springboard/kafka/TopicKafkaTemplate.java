package com.springboard.kafka;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;

/**
 * The template {@link KafkaProducerRegistry} builds for one topic. Its {@code spring.kafka.template}
 * timer is named after the topic, also when a service exposes the template as a {@code @Bean}:
 * Spring would otherwise set the timer up a second time, named after the bean, and leave the one
 * named after the topic at zero.
 */
class TopicKafkaTemplate<K, V> extends KafkaTemplate<K, V> {

	private final AtomicBoolean initialized = new AtomicBoolean();

	TopicKafkaTemplate(ProducerFactory<K, V> producerFactory, String topic) {
		super(producerFactory);
		setDefaultTopic(topic);
		setBeanName(topic);
	}

	/** Builds the timer once: the registry calls this, and so does Spring when the template is a bean. */
	@Override
	public void afterSingletonsInstantiated() {
		if (initialized.compareAndSet(false, true)) {
			super.afterSingletonsInstantiated();
		}
	}
}
