package com.springboard.kafka;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;

import com.springboard.utils.DefaultObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * Builds a listener container factory from a {@link KafkaConsumerBuilder}, for a service's
 * {@code @Bean} that a {@code @KafkaListener} names in {@code containerFactory}.
 *
 * <p>The factory goes through Boot's configurer first, so it gets what Boot's own factory gets:
 * {@code spring.kafka.listener.*}, a virtual-thread consumer per container when virtual threads are
 * on, the error handler (springboard's retry-then-dead-letter unless the service declares its
 * own), the {@link MdcRecordInterceptor} and the client metrics. The builder's settings come last.
 *
 * <p>Both deserializers are wrapped in {@link ErrorHandlingDeserializer}: a record that can't be read
 * reaches the error handler, which sends it to the dead-letter topic without retrying, instead of
 * failing the poll on the same offset forever. A batch listener is called only with the records
 * before it ({@link ReadablePrefixBatchListener}, through {@link ReadablePrefixContainerFactory}). Each value keeps the bytes it arrived with, which
 * is what a dead-letter copy carries ({@link RawValueDeserializer}).
 */
@RequiredArgsConstructor
public class KafkaListenerFactories {

	private final KafkaProperties kafkaProperties;
	private final KafkaConnectionDetails connectionDetails;
	private final ConcurrentKafkaListenerContainerFactoryConfigurer configurer;
	private final ObjectProvider<DefaultKafkaConsumerFactoryCustomizer> customizers;

	@SuppressWarnings({ "unchecked", "rawtypes" })
	public <T extends KafkaMessage<?>> ConcurrentKafkaListenerContainerFactory<String, T> create(
			KafkaConsumerBuilder<T> builder) {
		ConcurrentKafkaListenerContainerFactory<String, T> factory = new ReadablePrefixContainerFactory<>();
		configurer.configure((ConcurrentKafkaListenerContainerFactory) factory, (ConsumerFactory) consumerFactory(builder));
		if (builder.getConcurrency() != null) {
			factory.setConcurrency(builder.getConcurrency());
		}
		if (builder.getBatchListener() != null) {
			factory.setBatchListener(builder.getBatchListener());
		}
		if (builder.getMicrometerEnabled() != null) {
			factory.getContainerProperties().setMicrometerEnabled(builder.getMicrometerEnabled());
		}
		if (builder.getErrorHandler() != null) {
			factory.setCommonErrorHandler(builder.getErrorHandler());
		}
		return factory;
	}

	private <T extends KafkaMessage<?>> DefaultKafkaConsumerFactory<String, T> consumerFactory(
			KafkaConsumerBuilder<T> builder) {
		Map<String, Object> config = new HashMap<>(
				KafkaConfigBuilder.of(kafkaProperties).consumer().withConnectionDetails(connectionDetails).build());
		config.putAll(builder.overrides());
		config.remove(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG);
		config.remove(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG);
		// Configured through spring.json.* rather than setters, which the deserializer refuses to combine
		// with any spring.json.* key the service sets in yaml.
		config.put(JacksonJsonDeserializer.VALUE_DEFAULT_TYPE, builder.getClazz());
		// The type header stays on the record, so a dead-letter copy still says what it is.
		config.put(JacksonJsonDeserializer.REMOVE_TYPE_INFO_HEADERS, false);
		config.put(JacksonJsonDeserializer.TYPE_MAPPINGS, typeMappings(builder.getClazz(), config));
		if (builder.getTrustedPackages() != null || !config.containsKey(JacksonJsonDeserializer.TRUSTED_PACKAGES)) {
			config.put(JacksonJsonDeserializer.TRUSTED_PACKAGES, String.join(",", builder.effectiveTrustedPackages()));
		}
		DefaultKafkaConsumerFactory<String, T> factory = new DefaultKafkaConsumerFactory<>(config,
				new ErrorHandlingDeserializer<>(new StringDeserializer()), new ErrorHandlingDeserializer<>(
						new RawValueDeserializer<>(new JacksonJsonDeserializer<T>(DefaultObjectMapper.getInstance()))));
		customizers.orderedStream().forEach(customizer -> customizer.customize(factory));
		return factory;
	}

	/**
	 * Maps a {@code __TypeId__} header naming {@code clazz} straight to it, so the deserializer finds the
	 * class in a map instead of loading it by name for every record. A mapping the service set in yaml
	 * comes after, so it wins for the same name.
	 */
	private String typeMappings(Class<?> clazz, Map<String, Object> config) {
		String own = clazz.getName() + ":" + clazz.getName();
		Object configured = config.get(JacksonJsonDeserializer.TYPE_MAPPINGS);
		return configured == null || configured.toString().isBlank() ? own : own + "," + configured;
	}
}
