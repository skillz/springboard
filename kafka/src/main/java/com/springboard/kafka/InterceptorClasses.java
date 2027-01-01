package com.springboard.kafka;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.kafka.clients.producer.ProducerConfig;

/**
 * Adds {@link MdcKafkaProducerInterceptor} to a producer's {@code interceptor.classes}, keeping any
 * interceptor the service configured and never adding it twice.
 */
final class InterceptorClasses {

	/** {@code interceptor.classes} for {@code config}, with the MDC interceptor last. */
	List<String> withMdc(Map<String, Object> config) {
		List<String> classes = new ArrayList<>();
		Object configured = config.get(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG);
		if (configured instanceof Collection<?> entries) {
			entries.forEach(entry -> add(classes, entry));
		} else if (configured != null) {
			add(classes, configured);
		}
		String mdc = MdcKafkaProducerInterceptor.class.getName();
		if (!classes.contains(mdc)) {
			classes.add(mdc);
		}
		return classes;
	}

	private void add(List<String> classes, Object entry) {
		if (entry instanceof Class<?> type) {
			classes.add(type.getName());
			return;
		}
		for (String name : StringUtils.split(entry.toString(), ',')) {
			if (StringUtils.isNotBlank(name)) {
				classes.add(name.trim());
			}
		}
	}
}
