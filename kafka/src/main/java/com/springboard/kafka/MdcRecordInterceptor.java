package com.springboard.kafka;

import java.util.Map;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.RecordInterceptor;

import com.springboard.context.CustomHeaders;
import com.springboard.utils.IdGenerator;

/**
 * Puts every {@link CustomHeaders} entry a record carries into MDC before the listener runs, and
 * puts the thread's MDC back as it was after the record is done: anything the listener added is
 * gone too. "Done" is {@code afterRecord}, which the container calls after the error handler, so
 * retry and dead-letter log lines carry the record's ids too. The rules for each value are
 * {@link RecordMdc}'s.
 *
 * <p>Record listeners only: a batch listener sees many records at once, so its MDC is left empty.
 */
public class MdcRecordInterceptor implements RecordInterceptor<Object, Object> {

	/** The container calls intercept and afterRecord on the same thread for one record. */
	private static final ThreadLocal<Map<String, String>> PREVIOUS_MDC = new ThreadLocal<>();

	private final RecordMdc recordMdc;

	public MdcRecordInterceptor(IdGenerator idGenerator) {
		this.recordMdc = new RecordMdc(idGenerator);
	}

	@Override
	public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
			Consumer<Object, Object> consumer) {
		PREVIOUS_MDC.set(recordMdc.fill(record));
		return record;
	}

	@Override
	public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
		Map<String, String> previous = PREVIOUS_MDC.get();
		PREVIOUS_MDC.remove();
		if (previous != null) {
			recordMdc.restore(previous);
		}
	}
}
