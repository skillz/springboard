package com.springboard.redis.queue;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * DTO for messages on the {@code events} pub/sub channel: {@code {id, event, data}}. For
 * {@code failed}/{@code retrying} events {@code data} is the error message string; for
 * {@code succeeded}/{@code progress} it is the (arbitrary) result/progress value.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
final class EventMessage {

	private String id;
	private String event;
	private Object data;
}
