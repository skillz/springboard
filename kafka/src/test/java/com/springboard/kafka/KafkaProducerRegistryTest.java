package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.IntegerSerializer;
import org.apache.kafka.common.serialization.LongSerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;

import io.micrometer.core.instrument.MeterRegistry;

class KafkaProducerRegistryTest {

	@Test
	void sameTopic_returnsTheSameTemplate_firstSettingsWin() {
		KafkaTestContexts.runner().run(context -> {
			KafkaProducerRegistry registry = context.getBean(KafkaProducerRegistry.class);

			KafkaTemplate<String, OrderMessage> first = registry.register(orders());
			KafkaTemplate<String, OrderMessage> again = registry.register(orders().lingerMs(99));

			assertThat(again).isSameAs(first);
			assertThat(registry.<OrderMessage>get("orders")).isSameAs(first);
			assertThat(registry.<OrderMessage>get("unknown")).isNull();
			assertThat(first.getDefaultTopic()).isEqualTo("orders");
		});
	}

	@Test
	void topicsWithTheSameSettings_shareOneProducer() {
		KafkaTestContexts.runner().run(context -> {
			KafkaProducerRegistry registry = context.getBean(KafkaProducerRegistry.class);

			KafkaTemplate<String, OrderMessage> orders = registry.register(orders());
			KafkaTemplate<String, OrderMessage> refunds = registry.register(KafkaProducerBuilder.<OrderMessage>builder()
					.topic("refunds"));

			assertThat(refunds.getProducerFactory()).isSameAs(orders.getProducerFactory());
			assertThat(registry.producerFactoryCount()).isEqualTo(1);
		});
	}

	@Test
	void topicWithItsOwnSettings_getsItsOwnProducer() {
		KafkaTestContexts.runner().run(context -> {
			KafkaProducerRegistry registry = context.getBean(KafkaProducerRegistry.class);

			KafkaTemplate<String, OrderMessage> orders = registry.register(orders());
			KafkaTemplate<String, OrderMessage> telemetry = registry.register(KafkaProducerBuilder.<OrderMessage>builder()
					.topic("telemetry").idempotence(false).acks("1"));

			assertThat(telemetry.getProducerFactory()).isNotSameAs(orders.getProducerFactory());
			assertThat(registry.producerFactoryCount()).isEqualTo(2);
			assertThat(telemetry.getProducerFactory().getConfigurationProperties())
					.containsEntry(ProducerConfig.ACKS_CONFIG, "1")
					.containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false);
		});
	}

	@Test
	void producerConfig_startsFromSpringKafka_thenTheBuilder() {
		KafkaTestContexts.runner()
				.withPropertyValues("spring.kafka.bootstrap-servers=broker-1:9092,broker-2:9092",
						"spring.kafka.properties.security.protocol=SSL",
						"spring.kafka.producer.properties.linger.ms=25")
				.run(context -> {
					Map<String, Object> config = context.getBean(KafkaProducerRegistry.class)
							.register(orders().compressionType("zstd")).getProducerFactory().getConfigurationProperties();

					assertThat(config).containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
							List.of("broker-1:9092", "broker-2:9092"))
							.containsEntry("security.protocol", "SSL")
							.containsEntry(ProducerConfig.LINGER_MS_CONFIG, "25")
							.containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "zstd")
							.containsEntry(ProducerConfig.ACKS_CONFIG, "all")
							.containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000")
							.containsEntry(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG,
									List.of(MdcKafkaProducerInterceptor.class.getName()));
				});
	}

	@Test
	void servicesOwnInterceptor_isKept_beforeTheMdcOne() {
		KafkaTestContexts.runner()
				.withPropertyValues("spring.kafka.producer.properties.interceptor.classes=com.example.AuditInterceptor")
				.run(context -> assertThat(context.getBean(KafkaProducerRegistry.class).register(orders())
						.getProducerFactory().getConfigurationProperties()
						.get(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG))
						.isEqualTo(List.of("com.example.AuditInterceptor", MdcKafkaProducerInterceptor.class.getName())));
	}

	@Test
	@SuppressWarnings("unchecked")
	void everyProducer_writesByType_jsonForMessages_bytesAndKafkaTypesUnchanged() {
		KafkaTestContexts.runner().run(context -> {
			ProducerFactory<String, OrderMessage> factory = context.getBean(KafkaProducerRegistry.class).register(orders())
					.getProducerFactory();
			Serializer<Object> values = (Serializer<Object>) (Serializer<?>) factory.getValueSerializerSupplier().get();
			Serializer<Object> keys = (Serializer<Object>) (Serializer<?>) factory.getKeySerializerSupplier().get();
			Headers headers = new RecordHeaders();

			byte[] json = values.serialize("orders", headers, OrderMessage.builder()
					.data(new OrderMessage.Order("o-1", BigDecimal.ONE)).build());

			assertThat(new String(json, StandardCharsets.UTF_8)).contains("\"orderId\":\"o-1\"");
			assertThat(headers.lastHeader("__TypeId__").value()).asString(StandardCharsets.UTF_8)
					.isEqualTo(OrderMessage.class.getName());
			byte[] raw = { 1, 2, 3 };
			assertThat(values.serialize("orders", new RecordHeaders(), raw)).isSameAs(raw);
			assertThat(values.serialize("orders", new RecordHeaders(), "plain")).asString(StandardCharsets.UTF_8)
					.isEqualTo("plain");
			assertThat(keys.serialize("orders", new RecordHeaders(), "k")).asString(StandardCharsets.UTF_8).isEqualTo("k");
			assertThat(keys.serialize("orders", new RecordHeaders(), 5L)).isEqualTo(new LongSerializer().serialize("t", 5L));
			assertThat(keys.serialize("orders", new RecordHeaders(), 7)).isEqualTo(new IntegerSerializer().serialize("t", 7));
		});
	}

	@Test
	void deadLetters_goThroughTheProducerTemplatesWithDefaultSettingsUse() {
		KafkaTestContexts.runner().run(context -> {
			KafkaProducerRegistry registry = context.getBean(KafkaProducerRegistry.class);

			assertThat(registry.deadLetterTemplate().getProducerFactory())
					.isSameAs(registry.register(orders()).getProducerFactory());
			assertThat(registry.producerFactoryCount()).isEqualTo(1);
		});
	}

	@Test
	void templateExposedAsABean_keepsTheTopicAsItsTimerName() {
		KafkaTestContexts.runner().withUserConfiguration(OrdersTemplateBean.class).run(context -> {
			// The timer exists from the start; Spring's bean callbacks must not rename it or add another.
			assertThat(context.getBean(MeterRegistry.class).find("spring.kafka.template").timers())
					.extracting(timer -> timer.getId().getTag("name")).containsOnly("orders");
		});
	}

	@Test
	void producerSettingsKafkaRejects_failStartup_notTheFirstSend() {
		KafkaTestContexts.runner().withPropertyValues("spring.kafka.producer.acks=1").run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).rootCause().isInstanceOf(ConfigException.class)
					.hasMessageContaining("acks");
		});
	}

	@Test
	void weakerAcks_withIdempotenceOn_failsAtRegister_withKafkasOwnException() {
		KafkaTestContexts.runner().run(context -> assertThatThrownBy(() -> context.getBean(KafkaProducerRegistry.class)
				.register(orders().acks("1"))).isInstanceOf(ConfigException.class).hasMessageContaining("acks"));
	}

	@Test
	void weakerAcks_withIdempotenceTurnedOffInYaml_isAccepted() {
		KafkaTestContexts.runner().withPropertyValues("spring.kafka.producer.properties.enable.idempotence=false")
				.run(context -> assertThat(context.getBean(KafkaProducerRegistry.class).register(orders().acks("1")))
						.isNotNull());
	}

	@Test
	void builderSettingKafkaRejects_failsAtRegister() {
		KafkaTestContexts.runner().run(context -> assertThatThrownBy(() -> context.getBean(KafkaProducerRegistry.class)
				.register(orders().retries(0))).isInstanceOf(ConfigException.class).hasMessageContaining("retries"));
	}

	@Test
	void templates_getTheirTimerWhenMicrometerIsOn() {
		KafkaTestContexts.runner().run(context -> {
			KafkaProducerRegistry registry = context.getBean(KafkaProducerRegistry.class);

			assertThat(registry.register(orders())).extracting("micrometerHolder").isNotNull();
			assertThat(registry.register(KafkaProducerBuilder.<OrderMessage>builder().topic("quiet")
					.micrometerEnabled(false))).extracting("micrometerHolder").isNull();
		});
	}

	@Test
	void builderMistake_failsAtRegister() {
		KafkaTestContexts.runner().run(context -> assertThatThrownBy(() -> context.getBean(KafkaProducerRegistry.class)
				.register(KafkaProducerBuilder.<OrderMessage>builder())).isInstanceOf(IllegalArgumentException.class));
	}

	@Test
	void closingTheContext_closesEveryProducer() {
		KafkaTestContexts.runner().run(context -> {
			KafkaProducerRegistry registry = context.getBean(KafkaProducerRegistry.class);
			registry.register(orders());

			registry.close();

			assertThat(registry.<OrderMessage>get("orders")).isNull();
			assertThat(registry.producerFactoryCount()).isZero();
		});
	}

	@Test
	void sendToABrokerThatIsDown_failsWithinMaxBlock_notKafkasMinute() {
		KafkaTestContexts.runner()
				.withPropertyValues("spring.kafka.bootstrap-servers=127.0.0.1:1",
						"spring.kafka.producer.properties.max.block.ms=1500")
				.run(context -> {
					KafkaTemplate<String, OrderMessage> orders = context.getBean(KafkaProducerRegistry.class)
							.register(orders());
					long started = System.nanoTime();

					assertThatThrownBy(() -> orders.sendDefault("k", new OrderMessage()).get(10, TimeUnit.SECONDS))
							.isNotNull();

					assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
				});
	}

	@Test
	void defaultMaxBlock_isFiveSeconds() {
		KafkaTestContexts.runner().run(context -> assertThat(((DefaultKafkaProducerFactory<?, ?>) context
				.getBean(KafkaProducerRegistry.class).register(orders()).getProducerFactory())
				.getConfigurationProperties()).containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000")
				.containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "30000"));
	}

	private KafkaProducerBuilder<OrderMessage> orders() {
		return KafkaProducerBuilder.<OrderMessage>builder().topic("orders");
	}

	@Configuration(proxyBeanMethods = false)
	static class OrdersTemplateBean {

		@Bean
		KafkaTemplate<String, OrderMessage> ordersKafkaTemplate(KafkaProducerRegistry registry) {
			return registry.register(KafkaProducerBuilder.<OrderMessage>builder().topic("orders"));
		}
	}
}
