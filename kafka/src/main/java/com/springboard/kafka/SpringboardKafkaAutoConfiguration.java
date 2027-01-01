package com.springboard.kafka;

import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;

import com.springboard.utils.IdGenerator;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.ValidationException;

/**
 * springboard's additions to Spring Boot's Kafka auto-configuration. Boot owns the connection
 * ({@code spring.kafka.*}); this adds the producer registry and the listener-factory builder, MDC
 * propagation both ways, and retry-then-dead-letter error handling.
 *
 * <p>The error handler and the record interceptor are beans, so Boot's configurer puts them on
 * every listener container factory it configures: Boot's own default factory and every factory
 * {@link KafkaListenerFactories} builds. A service replaces either by declaring its own bean.
 *
 * <p>Consumer checks and client-metrics refreshes share one scheduler ({@link SharedKafkaScheduler})
 * instead of a platform thread per consumer and producer.
 */
@AutoConfiguration(after = KafkaAutoConfiguration.class)
@EnableConfigurationProperties(KafkaRetryConfig.class)
public class SpringboardKafkaAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public KafkaProducerRegistry kafkaProducerRegistry(KafkaProperties kafkaProperties,
			KafkaConnectionDetails kafkaConnectionDetails,
			ObjectProvider<DefaultKafkaProducerFactoryCustomizer> customizers, ApplicationContext applicationContext) {
		return new KafkaProducerRegistry(kafkaProperties, kafkaConnectionDetails, customizers, applicationContext);
	}

	@Bean
	@ConditionalOnMissingBean
	public KafkaListenerFactories kafkaListenerFactories(KafkaProperties kafkaProperties,
			KafkaConnectionDetails kafkaConnectionDetails, ConcurrentKafkaListenerContainerFactoryConfigurer configurer,
			ObjectProvider<DefaultKafkaConsumerFactoryCustomizer> customizers) {
		return new KafkaListenerFactories(kafkaProperties, kafkaConnectionDetails, configurer, customizers);
	}

	/**
	 * Every producer factory Boot's customizers reach (Boot's own and the registry's) sends the
	 * context headers, and has its settings checked by Kafka when it is built, at startup, rather
	 * than at the first send.
	 */
	@Bean
	public DefaultKafkaProducerFactoryCustomizer springboardProducerFactoryCustomizer() {
		InterceptorClasses interceptorClasses = new InterceptorClasses();
		ProducerConfigCheck configCheck = new ProducerConfigCheck();
		return factory -> {
			factory.updateConfigs(Map.of(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG,
					interceptorClasses.withMdc(factory.getConfigurationProperties())));
			configCheck.check(factory.getConfigurationProperties());
		};
	}

	@Bean
	SharedKafkaScheduler springboardKafkaScheduler(MeterRegistry meterRegistry) {
		return new SharedKafkaScheduler(meterRegistry);
	}

	/** Static, and resolves the scheduler lazily, so the post-processor doesn't create beans early. */
	@Bean
	static ListenerSchedulerPostProcessor springboardListenerSchedulerPostProcessor(
			ObjectProvider<SharedKafkaScheduler> sharedScheduler) {
		return new ListenerSchedulerPostProcessor(sharedScheduler);
	}

	/**
	 * Runs after Boot's metrics customizers (Boot's auto-configuration registers them first, and
	 * unordered customizers keep that order), so it finds the listeners Boot added and swaps them.
	 */
	@Bean
	DefaultKafkaConsumerFactoryCustomizer springboardConsumerMetricsCustomizer(SharedKafkaScheduler sharedScheduler) {
		return sharedScheduler::applyTo;
	}

	@Bean
	DefaultKafkaProducerFactoryCustomizer springboardProducerMetricsCustomizer(SharedKafkaScheduler sharedScheduler) {
		return sharedScheduler::applyTo;
	}

	/** To add an interceptor of its own, a service declares a {@code CompositeRecordInterceptor} bean that includes this one. */
	@Bean
	@ConditionalOnMissingBean(RecordInterceptor.class)
	public MdcRecordInterceptor mdcRecordInterceptor(IdGenerator idGenerator) {
		return new MdcRecordInterceptor(idGenerator);
	}

	/**
	 * Retries a failed record in place per {@link KafkaRetryConfig}, then publishes it to
	 * {@code <topic>-dlt}. A record that can't be read and a {@code jakarta.validation} failure skip
	 * the retries; every other failure, a {@code SpringboardException} of any status included, is
	 * retried, since a 404 from a lagging replica or a 409 from a busy lock can pass a moment later.
	 *
	 * <p>The rest of the poll is kept in memory after a failure rather than fetched again: a fetch
	 * waits up to {@code fetch.max.wait.ms}, which held unreadable records to about 11 a second. The
	 * failed record's context headers are in MDC meanwhile, also when it couldn't be read.
	 */
	@Bean
	@ConditionalOnMissingBean(CommonErrorHandler.class)
	public DefaultErrorHandler springboardKafkaErrorHandler(KafkaProducerRegistry kafkaProducerRegistry,
			KafkaRetryConfig retryConfig, MeterRegistry meterRegistry, IdGenerator idGenerator) {
		DefaultErrorHandler handler = new MdcDefaultErrorHandler(
				new CountingDeadLetterPublishingRecoverer(kafkaProducerRegistry.deadLetterTemplate(), meterRegistry),
				retryConfig.backOff(), new RecordMdc(idGenerator));
		handler.addNotRetryableExceptions(ValidationException.class);
		handler.setSeekAfterError(false);
		handler.setRetryListeners(new MetricsRetryListener(meterRegistry, retryConfig.getMaxAttempts()));
		return handler;
	}
}
