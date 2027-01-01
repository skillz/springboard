package com.springboard.kafka;

import java.math.BigDecimal;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** A topic's message type as a service writes one. */
@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class OrderMessage extends KafkaMessage<OrderMessage.Order> {

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	public static class Order {
		private String orderId;
		private BigDecimal amount;
	}
}
