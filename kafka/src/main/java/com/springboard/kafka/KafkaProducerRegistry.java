package com.springboard.kafka;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.ByteBufferSerializer;
import org.apache.kafka.common.serialization.BytesSerializer;
import org.apache.kafka.common.serialization.DoubleSerializer;
import org.apache.kafka.common.serialization.FloatSerializer;
import org.apache.kafka.common.serialization.IntegerSerializer;
import org.apache.kafka.common.serialization.LongSerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.ShortSerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.serialization.UUIDSerializer;
import org.apache.kafka.common.utils.Bytes;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.DelegatingByTypeSerializer;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;

import com.springboard.utils.DefaultObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * One {@code KafkaTemplate} per topic, built on first {@link #register} and kept for the life of the
 * application; the first registration of a topic decides its settings. Templates whose settings
 * are the same share one producer factory, so they share one Kafka producer: its connections, its
 * I/O thread and its send buffer.
 *
 * <p>Every producer it builds starts from {@code spring.kafka.producer.*} (connection, TLS, SASL,
 * springboard's defaults and the service's yaml), applies the builder's overrides, writes keys as
 * strings and values as JSON with a {@code __TypeId__} header, and sends the {@code CustomHeaders}
 * from MDC. Boot's producer-factory customizers apply too, which is what gives each producer its
 * {@code kafka.producer.*} client metrics and checks its settings at startup.
 *
 * <p>Failed records are published to their dead-letter topics through the producer that templates
 * with default settings use, so dead-lettering adds no producer. Closing the registry closes every
 * producer.
 */
@Slf4j
public class KafkaProducerRegistry implements AutoCloseable {

	private final KafkaProperties kafkaProperties;
	private final KafkaConnectionDetails connectionDetails;
	private final ObjectProvider<DefaultKafkaProducerFactoryCustomizer> customizers;
	private final ApplicationContext applicationContext;
	private final InterceptorClasses interceptorClasses = new InterceptorClasses();
	private final ConcurrentMap<String, KafkaTemplate<String, ?>> templates = new ConcurrentHashMap<>();
	private final ConcurrentMap<Map<String, Object>, DefaultKafkaProducerFactory<Object, Object>> factories =
			new ConcurrentHashMap<>();
	private final KafkaTemplate<Object, Object> deadLetterTemplate;

	public KafkaProducerRegistry(KafkaProperties kafkaProperties, KafkaConnectionDetails connectionDetails,
			ObjectProvider<DefaultKafkaProducerFactoryCustomizer> customizers, ApplicationContext applicationContext) {
		this.kafkaProperties = kafkaProperties;
		this.connectionDetails = connectionDetails;
		this.customizers = customizers;
		this.applicationContext = applicationContext;
		this.deadLetterTemplate = new KafkaTemplate<>(factory(producerConfig(Map.of())));
	}

	/**
	 * The template for {@code builder}'s topic, building it on the first call. A later call for the
	 * same topic returns the existing template and ignores the builder's settings.
	 */
	@SuppressWarnings("unchecked")
	public <T extends KafkaMessage<?>> KafkaTemplate<String, T> register(KafkaProducerBuilder<T> builder) {
		Map<String, Object> config = producerConfig(builder.overrides());
		return (KafkaTemplate<String, T>) templates.computeIfAbsent(builder.getTopic(),
				topic -> template(topic, config, builder.isMicrometerEnabled()));
	}

	/** The template registered for {@code topic}, or {@code null} if none is. */
	@SuppressWarnings("unchecked")
	public <T extends KafkaMessage<?>> KafkaTemplate<String, T> get(String topic) {
		return (KafkaTemplate<String, T>) templates.get(topic);
	}

	/**
	 * Sends failed records to their dead-letter topic. A value arrives as the bytes the record was
	 * received with ({@link RawValueDeserializer}) or the raw bytes of one that couldn't be read, and
	 * goes out unchanged; anything else is written by type (see {@link #serializer()}).
	 */
	KafkaTemplate<Object, Object> deadLetterTemplate() {
		return deadLetterTemplate;
	}

	/** Producers built so far; one per distinct set of settings, not per topic. */
	int producerFactoryCount() {
		return factories.size();
	}

	@Override
	public void close() {
		templates.clear();
		factories.values().forEach(DefaultKafkaProducerFactory::destroy);
		factories.clear();
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private KafkaTemplate<String, Object> template(String topic, Map<String, Object> config,
			boolean micrometerEnabled) {
		TopicKafkaTemplate<String, Object> template = new TopicKafkaTemplate<>((ProducerFactory) factory(config), topic);
		template.setMicrometerEnabled(micrometerEnabled);
		// Not necessarily a bean, so the context is handed over by hand.
		template.setApplicationContext(applicationContext);
		template.afterSingletonsInstantiated();
		log.info("Created KafkaTemplate for topic '{}'", topic);
		return template;
	}

	private DefaultKafkaProducerFactory<Object, Object> factory(Map<String, Object> config) {
		return factories.computeIfAbsent(config, this::producerFactory);
	}

	private Map<String, Object> producerConfig(Map<String, Object> overrides) {
		Map<String, Object> config = new HashMap<>(
				KafkaConfigBuilder.of(kafkaProperties).producer().withConnectionDetails(connectionDetails).build());
		config.putAll(overrides);
		config.put(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG, interceptorClasses.withMdc(config));
		// The factory is given serializer instances; drop the classes so equal settings compare equal.
		config.remove(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG);
		config.remove(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG);
		return Map.copyOf(config);
	}

	private DefaultKafkaProducerFactory<Object, Object> producerFactory(Map<String, Object> config) {
		DefaultKafkaProducerFactory<Object, Object> factory = new DefaultKafkaProducerFactory<>(config, serializer(),
				serializer());
		customizers.orderedStream().forEach(customizer -> customizer.customize(factory));
		return factory;
	}

	/**
	 * Writes keys and values by type: raw bytes unchanged (a dead-letter value), strings and the types
	 * Kafka's standard serializers cover as those serializers would (a dead-letter key read with one of
	 * them goes out as it came in), anything else as JSON with a type header (every message).
	 */
	private DelegatingByTypeSerializer serializer() {
		Map<Class<?>, Serializer<?>> delegates = new LinkedHashMap<>();
		delegates.put(byte[].class, new ByteArraySerializer());
		delegates.put(String.class, new StringSerializer());
		delegates.put(Long.class, new LongSerializer());
		delegates.put(Integer.class, new IntegerSerializer());
		delegates.put(Short.class, new ShortSerializer());
		delegates.put(Double.class, new DoubleSerializer());
		delegates.put(Float.class, new FloatSerializer());
		delegates.put(UUID.class, new UUIDSerializer());
		delegates.put(Bytes.class, new BytesSerializer());
		delegates.put(ByteBuffer.class, new ByteBufferSerializer());
		delegates.put(Object.class, new JacksonJsonSerializer<>(DefaultObjectMapper.getInstance()));
		return new DelegatingByTypeSerializer(delegates, true);
	}
}
