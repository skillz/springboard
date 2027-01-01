package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.CommonLoggingErrorHandler;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;

class SpringboardKafkaAutoConfigurationTest {

	@Test
	void springboardBeans_areThere_nextToBoots() {
		KafkaTestContexts.runner().run(context -> {
			assertThat(context).hasNotFailed()
					.hasSingleBean(KafkaProducerRegistry.class)
					.hasSingleBean(KafkaListenerFactories.class)
					.hasSingleBean(MdcRecordInterceptor.class)
					.hasSingleBean(KafkaRetryConfig.class)
					.hasBean("springboardKafkaErrorHandler")
					.hasBean("kafkaTemplate")
					.hasBean("kafkaListenerContainerFactory");
		});
	}

	@Test
	void bootsDefaultListenerFactory_getsTheErrorHandlerAndTheMdcInterceptor() {
		KafkaTestContexts.runner().run(context -> {
			ConcurrentMessageListenerContainer<?, ?> container = container(
					context.getBean("kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory.class));

			assertThat(container.getCommonErrorHandler()).isSameAs(context.getBean("springboardKafkaErrorHandler"));
			assertThat(container.getRecordInterceptor()).isSameAs(context.getBean(MdcRecordInterceptor.class));
		});
	}

	@Test
	void listenerContainers_runOnVirtualThreads() {
		KafkaTestContexts.runner().run(context -> {
			ConcurrentMessageListenerContainer<?, ?> container = container(
					context.getBean("kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory.class));

			CompletableFuture<Boolean> virtual = new CompletableFuture<>();
			assertThat(container.getContainerProperties().getListenerTaskExecutor())
					.isInstanceOf(SimpleAsyncTaskExecutor.class);
			container.getContainerProperties().getListenerTaskExecutor()
					.execute(() -> virtual.complete(Thread.currentThread().isVirtual()));

			assertThat(virtual.get(5, TimeUnit.SECONDS)).isTrue();
		});
	}

	@Test
	void bootsDefaultProducerFactory_sendsTheContextHeaders() {
		KafkaTestContexts.runner().run(context -> {
			DefaultKafkaProducerFactory<?, ?> factory = context.getBean(DefaultKafkaProducerFactory.class);

			assertThat(factory.getConfigurationProperties().get(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG))
					.isEqualTo(List.of(MdcKafkaProducerInterceptor.class.getName()));
		});
	}

	@Test
	void retryConfig_bindsFromYaml() {
		KafkaTestContexts.runner()
				.withPropertyValues("springboard.kafka.consumer.retry.initial-interval=200ms",
						"springboard.kafka.consumer.retry.max-attempts=2")
				.run(context -> {
					KafkaRetryConfig config = context.getBean(KafkaRetryConfig.class);
					assertThat(config.getInitialInterval()).hasMillis(200);
					assertThat(config.getMaxAttempts()).isEqualTo(2);
				});
	}

	@Test
	void retryConfig_outOfRange_failsStartup() {
		KafkaTestContexts.runner().withPropertyValues("springboard.kafka.consumer.retry.max-attempts=0")
				.run(context -> assertThat(context).hasFailed());
		KafkaTestContexts.runner().withPropertyValues("springboard.kafka.consumer.retry.initial-interval=0ms")
				.run(context -> assertThat(context).hasFailed());
		KafkaTestContexts.runner().withPropertyValues("springboard.kafka.consumer.retry.multiplier=0.5")
				.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void servicesErrorHandler_replacesSpringboards_everywhere() {
		KafkaTestContexts.runner().withUserConfiguration(ServiceErrorHandler.class).run(context -> {
			assertThat(context).doesNotHaveBean("springboardKafkaErrorHandler").hasSingleBean(CommonErrorHandler.class);
			ConcurrentMessageListenerContainer<?, ?> container = container(
					context.getBean("kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory.class));
			assertThat(container.getCommonErrorHandler()).isInstanceOf(CommonLoggingErrorHandler.class);
		});
	}

	@Test
	void servicesRecordInterceptor_replacesTheMdcOne() {
		KafkaTestContexts.runner().withUserConfiguration(ServiceRecordInterceptor.class).run(context -> {
			assertThat(context).doesNotHaveBean(MdcRecordInterceptor.class).hasSingleBean(RecordInterceptor.class);
		});
	}

	@Test
	void springboardsErrorHandler_isADefaultErrorHandler() {
		KafkaTestContexts.runner().run(context -> assertThat(context.getBean("springboardKafkaErrorHandler"))
				.isInstanceOf(DefaultErrorHandler.class));
	}

	@Test
	void springboardsErrorHandler_keepsTheRestOfAPollInMemoryAfterAFailure_ratherThanFetchingItAgain() {
		KafkaTestContexts.runner().run(context -> assertThat(
				context.getBean("springboardKafkaErrorHandler", DefaultErrorHandler.class).isSeekAfterError()).isFalse());
	}

	private ConcurrentMessageListenerContainer<?, ?> container(ConcurrentKafkaListenerContainerFactory<?, ?> factory) {
		return factory.createContainer("orders");
	}

	@Configuration(proxyBeanMethods = false)
	static class ServiceErrorHandler {
		@Bean
		CommonErrorHandler serviceErrorHandler() {
			return new CommonLoggingErrorHandler();
		}
	}

	@Configuration(proxyBeanMethods = false)
	static class ServiceRecordInterceptor {
		@Bean
		RecordInterceptor<Object, Object> serviceRecordInterceptor() {
			return (record, consumer) -> record;
		}
	}
}
