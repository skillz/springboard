package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.MethodKafkaListenerEndpoint;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.CommonLoggingErrorHandler;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.messaging.handler.annotation.support.DefaultMessageHandlerMethodFactory;
import org.springframework.util.ReflectionUtils;

import com.example.elsewhere.ElsewhereMessage;

class KafkaListenerFactoriesTest {

	private static final String ELSEWHERE = ElsewhereMessage.class.getName();

	@Test
	void factory_getsBootsListenerSetup_springboardsHandlerAndInterceptor() {
		KafkaTestContexts.runner().run(context -> {
			ConcurrentMessageListenerContainer<String, OrderMessage> container = context
					.getBean(KafkaListenerFactories.class).create(builder()).createContainer("orders");

			assertThat(container.getCommonErrorHandler()).isSameAs(context.getBean("springboardKafkaErrorHandler"));
			assertThat(container.getRecordInterceptor()).isSameAs(context.getBean(MdcRecordInterceptor.class));
			assertThat(container.getContainerProperties().getListenerTaskExecutor()).isNotNull();
		});
	}

	@Test
	void consumerConfig_startsFromSpringKafka_thenTheBuilder() {
		KafkaTestContexts.runner()
				.withPropertyValues("spring.kafka.bootstrap-servers=broker-1:9092",
						"spring.kafka.consumer.enable-auto-commit=true")
				.run(context -> {
					Map<String, Object> config = context.getBean(KafkaListenerFactories.class)
							.create(builder().maxPollRecords(50)).getConsumerFactory().getConfigurationProperties();

					assertThat(config).containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "cashier-orders")
							.containsEntry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 50)
							.containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
							.containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
							.doesNotContainKeys(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
									ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG);
				});
	}

	@Test
	void deserializers_handTheErrorHandlerWhatTheyCannotRead() {
		KafkaTestContexts.runner().run(context -> {
			ConsumerFactory<? super String, ? super OrderMessage> consumerFactory = context.getBean(KafkaListenerFactories.class)
					.create(builder()).getConsumerFactory();

			assertThat(consumerFactory.getKeyDeserializer()).isInstanceOf(ErrorHandlingDeserializer.class);
			assertThat(consumerFactory.getValueDeserializer()).isInstanceOf(ErrorHandlingDeserializer.class);
		});
	}

	@Test
	void builderListenerSettings_winOverBoots() {
		KafkaTestContexts.runner().withPropertyValues("spring.kafka.listener.concurrency=5").run(context -> {
			KafkaListenerFactories factories = context.getBean(KafkaListenerFactories.class);
			CommonLoggingErrorHandler ownHandler = new CommonLoggingErrorHandler();

			ConcurrentKafkaListenerContainerFactory<String, OrderMessage> tuned = factories.create(builder()
					.concurrency(2).batchListener(true).micrometerEnabled(false).errorHandler(ownHandler));
			ConcurrentKafkaListenerContainerFactory<String, OrderMessage> plain = factories.create(builder());

			ConcurrentMessageListenerContainer<String, OrderMessage> container = tuned.createContainer("orders");
			assertThat(container.getConcurrency()).isEqualTo(2);
			assertThat(tuned.isBatchListener()).isTrue();
			assertThat(container.getContainerProperties().isMicrometerEnabled()).isFalse();
			assertThat(container.getCommonErrorHandler()).isSameAs(ownHandler);
			assertThat(plain.createContainer("orders").getConcurrency()).isEqualTo(5);
			assertThat(plain.isBatchListener()).isNull();
		});
	}

	@Test
	void springJsonSettingsInYaml_areHonoured_andTheBuilderWins() {
		KafkaTestContexts.runner()
				.withPropertyValues(
						"spring.kafka.consumer.properties.spring.json.trusted.packages=com.example.elsewhere")
				.run(context -> {
					KafkaListenerFactories factories = context.getBean(KafkaListenerFactories.class);

					assertThat(read(factories.create(builder()), ELSEWHERE)).isInstanceOf(ElsewhereMessage.class);
					assertThat(read(factories.create(builder().trustedPackages("com.example")), ELSEWHERE)).isNull();
				});
		KafkaTestContexts.runner().run(context -> assertThat(
				read(context.getBean(KafkaListenerFactories.class).create(builder()), ELSEWHERE)).isNull());
	}

	@Test
	void readValue_keepsTheBytesItArrivedWith_forItsDeadLetterCopy() {
		KafkaTestContexts.runner().run(context -> {
			ConsumerFactory<? super String, ? super OrderMessage> consumerFactory = context
					.getBean(KafkaListenerFactories.class).create(builder()).getConsumerFactory();
			consumerFactory.createConsumer().close();
			Headers headers = typeHeaders();
			byte[] json = orderJson();

			assertThat(consumerFactory.getValueDeserializer().deserialize("orders", headers, json))
					.isInstanceOf(OrderMessage.class);
			assertThat(headers.lastHeader(RawValueDeserializer.HEADER).value()).isEqualTo(json);
			assertThat(headers.lastHeader("__TypeId__")).isNotNull();
		});
	}

	@Test
	void batchListener_staysWrapped_whenTheServiceSetsAContainerCustomizerOfItsOwn() {
		KafkaTestContexts.runner().run(context -> {
			ConcurrentKafkaListenerContainerFactory<String, OrderMessage> factory = context
					.getBean(KafkaListenerFactories.class).create(builder().batchListener(true));
			AtomicBoolean customized = new AtomicBoolean();
			factory.setContainerCustomizer(container -> customized.set(true));

			ConcurrentMessageListenerContainer<String, OrderMessage> container = factory
					.createListenerContainer(endpoint("onOrders", List.class));

			assertThat(customized).isTrue();
			assertThat(container.getContainerProperties().getMessageListener())
					.isInstanceOf(ReadablePrefixBatchListener.class);
		});
	}

	@Test
	void listenerTypeBatchInYaml_makesABatchFactory_whenTheBuilderDoesntSay_andTheBuilderWinsWhenItDoes() {
		KafkaTestContexts.runner().withPropertyValues("spring.kafka.listener.type=batch").run(context -> {
			KafkaListenerFactories factories = context.getBean(KafkaListenerFactories.class);
			ConcurrentKafkaListenerContainerFactory<String, OrderMessage> fromYaml = factories.create(builder());
			ConcurrentKafkaListenerContainerFactory<String, OrderMessage> fromBuilder = factories
					.create(builder().batchListener(false));

			assertThat(fromYaml.isBatchListener()).isTrue();
			assertThat(fromYaml.createListenerContainer(endpoint("onOrders", List.class)).getContainerProperties()
					.getMessageListener()).isInstanceOf(ReadablePrefixBatchListener.class);
			assertThat(fromBuilder.isBatchListener()).isFalse();
			assertThat(fromBuilder.createListenerContainer(endpoint("onOrder", OrderMessage.class)).getContainerProperties()
					.getMessageListener()).isNotInstanceOf(ReadablePrefixBatchListener.class);
		});
	}

	@Test
	void listenerTakingTheWholePoll_isNotWrapped() {
		KafkaTestContexts.runner().run(context -> assertThat(context.getBean(KafkaListenerFactories.class)
				.create(builder().batchListener(true)).createListenerContainer(endpoint("onPoll", ConsumerRecords.class))
				.getContainerProperties().getMessageListener()).isNotInstanceOf(ReadablePrefixBatchListener.class));
	}

	@Test
	void typeHeaderNamingTheBuildersClass_isMappedToIt_andAMappingInYamlStillWorks() {
		KafkaTestContexts.runner()
				.withPropertyValues("spring.kafka.consumer.properties.spring.json.type.mapping=order:" + ELSEWHERE)
				.run(context -> {
					ConcurrentKafkaListenerContainerFactory<String, OrderMessage> factory = context
							.getBean(KafkaListenerFactories.class).create(builder());

					assertThat(factory.getConsumerFactory().getConfigurationProperties())
							.containsEntry("spring.json.type.mapping", OrderMessage.class.getName() + ":"
									+ OrderMessage.class.getName() + ",order:" + ELSEWHERE);
					assertThat(read(factory, OrderMessage.class.getName())).isInstanceOf(OrderMessage.class);
					assertThat(read(factory, "order")).isInstanceOf(ElsewhereMessage.class);
				});
	}

	private MethodKafkaListenerEndpoint<String, OrderMessage> endpoint(String method, Class<?> parameter) {
		MethodKafkaListenerEndpoint<String, OrderMessage> endpoint = new MethodKafkaListenerEndpoint<>();
		endpoint.setBean(new Listeners());
		endpoint.setMethod(ReflectionUtils.findMethod(Listeners.class, method, parameter));
		endpoint.setTopics("orders");
		DefaultMessageHandlerMethodFactory handlerMethodFactory = new DefaultMessageHandlerMethodFactory();
		handlerMethodFactory.afterPropertiesSet();
		endpoint.setMessageHandlerMethodFactory(handlerMethodFactory);
		return endpoint;
	}

	static class Listeners {

		public void onOrders(List<OrderMessage> messages) {
			// A batch listener.
		}

		public void onOrder(OrderMessage message) {
			// A record listener.
		}

		public void onPoll(ConsumerRecords<String, OrderMessage> records) {
			// A listener that takes the whole poll.
		}
	}

	/** What the factory's consumers read from {@link #orderJson()} sent with {@code typeId}; null if they can't. */
	private Object read(ConcurrentKafkaListenerContainerFactory<String, OrderMessage> factory, String typeId) {
		ConsumerFactory<? super String, ? super OrderMessage> consumerFactory = factory.getConsumerFactory();
		// Deserializers are configured when the first consumer is created, as at container start.
		consumerFactory.createConsumer().close();
		Headers headers = new RecordHeaders();
		headers.add("__TypeId__", typeId.getBytes(StandardCharsets.UTF_8));
		return consumerFactory.getValueDeserializer().deserialize("orders", headers, orderJson());
	}

	private Headers typeHeaders() {
		Headers headers = new RecordHeaders();
		headers.add("__TypeId__", OrderMessage.class.getName().getBytes(StandardCharsets.UTF_8));
		return headers;
	}

	private byte[] orderJson() {
		return "{\"data\":{\"orderId\":\"o-1\",\"amount\":1}}".getBytes(StandardCharsets.UTF_8);
	}

	private KafkaConsumerBuilder<OrderMessage> builder() {
		return KafkaConsumerBuilder.<OrderMessage>builder().groupId("cashier-orders").clazz(OrderMessage.class);
	}
}
