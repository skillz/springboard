package com.springboard.kafka;

import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpoint;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;

/**
 * Wraps every batch {@code @KafkaListener} the factory creates in {@link ReadablePrefixBatchListener}.
 * It runs after the service's own container customizer and post-processor, so setting either doesn't
 * remove the wrapper, and it follows the listener's type however it was set: the builder,
 * {@code spring.kafka.listener.type}, or the {@code @KafkaListener} itself. A listener that takes the
 * whole poll ({@code ConsumerRecords}), and a container built by hand with no listener yet, are left alone.
 */
class ReadablePrefixContainerFactory<K, V> extends ConcurrentKafkaListenerContainerFactory<K, V> {

	@Override
	@SuppressWarnings({ "unchecked", "rawtypes" })
	protected void customizeContainer(ConcurrentMessageListenerContainer<K, V> container, KafkaListenerEndpoint endpoint) {
		super.customizeContainer(container, endpoint);
		if (container.getContainerProperties().getMessageListener() instanceof BatchMessageListener listener
				&& !listener.wantsPollResult()) {
			container.getContainerProperties().setMessageListener(new ReadablePrefixBatchListener<>(listener));
		}
	}
}
