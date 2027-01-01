package com.springboard.kafka;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;

import lombok.RequiredArgsConstructor;

/**
 * Gives every listener container factory bean, Boot's default one included, the shared scheduler
 * for its consumer check, so containers don't each start a thread for it.
 */
@RequiredArgsConstructor
class ListenerSchedulerPostProcessor implements BeanPostProcessor {

	private final ObjectProvider<SharedKafkaScheduler> sharedScheduler;

	@Override
	public Object postProcessAfterInitialization(Object bean, String beanName) {
		if (bean instanceof AbstractKafkaListenerContainerFactory<?, ?, ?> factory) {
			sharedScheduler.getObject().applyTo(factory.getContainerProperties());
		}
		return bean;
	}
}
