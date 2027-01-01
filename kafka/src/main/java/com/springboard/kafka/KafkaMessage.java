package com.springboard.kafka;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * The envelope every record produced or consumed through springboard carries: the topic's own
 * payload in {@code data}, plus the caller's request and user ids. A topic's message type extends
 * it ({@code class OrderMessage extends KafkaMessage<Order>}).
 *
 * <p>The context also travels as record headers ({@link MdcKafkaProducerInterceptor},
 * {@link MdcRecordInterceptor}), which is what puts it in the consumer's MDC; these fields are
 * for code that reads the payload. Unknown fields are ignored on read, so a field added later
 * doesn't break an older consumer.
 */
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public class KafkaMessage<T> {

	private T data;

	private String requestId;

	private Long userId;
}
