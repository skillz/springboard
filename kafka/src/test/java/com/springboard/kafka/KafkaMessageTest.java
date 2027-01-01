package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;

import com.springboard.utils.DefaultObjectMapper;

import tools.jackson.databind.JsonNode;

class KafkaMessageTest {

	private final OrderMessage message = OrderMessage.builder()
			.data(new OrderMessage.Order("o-1", new BigDecimal("123456789012345678.90")))
			.requestId("req-1")
			.userId(42L)
			.build();

	@Test
	void roundTrip_throughTheWireSerializers_keepsEveryFieldExactly() {
		RecordHeaders headers = new RecordHeaders();
		try (JacksonJsonSerializer<Object> serializer = new JacksonJsonSerializer<>(DefaultObjectMapper.getInstance());
				JacksonJsonDeserializer<OrderMessage> deserializer = new JacksonJsonDeserializer<>(OrderMessage.class,
						DefaultObjectMapper.getInstance())) {
			deserializer.addTrustedPackages(OrderMessage.class.getPackageName());

			byte[] bytes = serializer.serialize("orders", headers, message);
			assertThat(new String(headers.lastHeader("__TypeId__").value(), StandardCharsets.UTF_8))
					.isEqualTo(OrderMessage.class.getName());
			OrderMessage read = deserializer.deserialize("orders", headers, bytes);

			assertThat(read).isEqualTo(message);
			assertThat(read.getData().getAmount()).isEqualByComparingTo("123456789012345678.90").hasToString("123456789012345678.90");
		}
	}

	@Test
	void json_hasTheEnvelopeKeys_andOmitsNulls() {
		JsonNode tree = DefaultObjectMapper.getInstance().valueToTree(OrderMessage.builder().data(message.getData()).build());

		assertThat(tree.propertyNames()).containsExactlyInAnyOrder("data");
		assertThat(DefaultObjectMapper.getInstance().valueToTree(message).propertyNames())
				.containsExactlyInAnyOrder("data", "requestId", "userId");
	}

	@Test
	void read_ignoresFieldsItDoesNotKnow() {
		String json = """
				{"data":{"orderId":"o-1","amount":1.50,"coupon":"X"},"requestId":"req-1","tenantId":7}
				""";

		OrderMessage read = DefaultObjectMapper.convertJsonStringToObject(json, OrderMessage.class);

		assertThat(read.getData().getOrderId()).isEqualTo("o-1");
		assertThat(read.getData().getAmount()).isEqualByComparingTo("1.50");
		assertThat(read.getRequestId()).isEqualTo("req-1");
	}
}
