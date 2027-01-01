package com.springboard.kafka;

import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.util.backoff.BackOff;

/**
 * springboard's error handler: a {@link DefaultErrorHandler} that has the failed record's context
 * headers in MDC while it retries and dead-letters the record. The record interceptor already does
 * that for a record its listener failed on; a record that couldn't be read never reaches the
 * interceptor, and without this its retry and dead-letter log lines would carry none of its ids.
 *
 * <p>Record listeners only, as for the interceptor: a failed batch has many records.
 */
class MdcDefaultErrorHandler extends DefaultErrorHandler {

	private final RecordMdc recordMdc;

	MdcDefaultErrorHandler(ConsumerRecordRecoverer recoverer, BackOff backOff, RecordMdc recordMdc) {
		super(recoverer, backOff);
		this.recordMdc = recordMdc;
	}

	@Override
	public boolean handleOne(Exception thrownException, ConsumerRecord<?, ?> record, Consumer<?, ?> consumer,
			MessageListenerContainer container) {
		Map<String, String> previous = recordMdc.fill(record);
		try {
			return super.handleOne(thrownException, record, consumer, container);
		} finally {
			recordMdc.restore(previous);
		}
	}

	@Override
	public void handleRemaining(Exception thrownException, List<ConsumerRecord<?, ?>> records,
			Consumer<?, ?> consumer, MessageListenerContainer container) {
		Map<String, String> previous = recordMdc.fill(records.getFirst());
		try {
			super.handleRemaining(thrownException, records, consumer, container);
		} finally {
			recordMdc.restore(previous);
		}
	}
}
