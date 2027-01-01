package com.springboard.kafka;

import java.util.ArrayList;
import java.util.List;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.jspecify.annotations.Nullable;
import org.springframework.core.log.LogAccessor;
import org.springframework.kafka.listener.BatchAcknowledgingConsumerAwareMessageListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.adapter.AbstractDelegatingMessageListenerAdapter;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.KafkaUtils;
import org.springframework.kafka.support.serializer.SerializationUtils;

/**
 * Keeps a record that couldn't be read away from a batch listener, and keeps it from taking the
 * readable records down with it.
 *
 * <p>For a poll of {@code A, B, X, C, D} where {@code X} couldn't be read, the listener is called
 * with {@code [A, B]}. When that returns, {@code A} and {@code B} are committed, {@code X} goes to
 * its dead-letter topic without retries, and the listener is called again with {@code [C, D]}. If
 * the call throws {@code BatchListenerFailedException}, directly or as the cause of Spring's
 * wrapper, that stands. If it throws anything else, the failure is pinned on {@code A}, which is
 * retried and then dead-lettered as a record listener's would be. A batch with no unreadable record
 * reaches the listener unchanged.
 *
 * <p>Calling the listener with a shorter list, rather than the whole poll with a marker in it, is
 * what makes the commit safe: a listener that reads the whole list first ({@code saveAll}, a copy)
 * would fail at the marker having written nothing, yet the records before it would be committed.
 */
class ReadablePrefixBatchListener<K, V> extends AbstractDelegatingMessageListenerAdapter<BatchMessageListener<K, V>>
		implements BatchAcknowledgingConsumerAwareMessageListener<K, V> {

	private static final LogAccessor LOGGER = new LogAccessor(ReadablePrefixBatchListener.class);

	ReadablePrefixBatchListener(BatchMessageListener<K, V> delegate) {
		super(delegate);
	}

	@Override
	public void onMessage(List<ConsumerRecord<K, V>> records, @Nullable Acknowledgment acknowledgment,
			@Nullable Consumer<?, ?> consumer) {
		int unreadable = firstUnreadable(records);
		if (unreadable < 0) {
			invokeDelegate(records, acknowledgment, consumer);
			return;
		}
		if (unreadable > 0) {
			try {
				invokeDelegate(new ArrayList<>(records.subList(0, unreadable)), acknowledgment, consumer);
			} catch (RuntimeException e) {
				if (namesItsRecord(e)) {
					throw e;
				}
				throw new BatchListenerFailedException("Batch listener failed on the records before one that couldn't be read",
						e, records.getFirst());
			}
		}
		ConsumerRecord<K, V> record = records.get(unreadable);
		throw new BatchListenerFailedException("Record couldn't be read", deserializationFailure(record), record);
	}

	@Override
	public void onMessage(List<ConsumerRecord<K, V>> data) {
		onMessage(data, null, null);
	}

	@Override
	public void onMessage(List<ConsumerRecord<K, V>> data, @Nullable Acknowledgment acknowledgment) {
		onMessage(data, acknowledgment, null);
	}

	@Override
	public void onMessage(List<ConsumerRecord<K, V>> data, @Nullable Consumer<?, ?> consumer) {
		onMessage(data, null, consumer);
	}

	private int firstUnreadable(List<ConsumerRecord<K, V>> records) {
		for (int i = 0; i < records.size(); i++) {
			if (records.get(i).headers().lastHeader(KafkaUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER) != null
					|| records.get(i).headers().lastHeader(KafkaUtils.KEY_DESERIALIZER_EXCEPTION_HEADER) != null) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * Spring's adapter wraps what a {@code @KafkaListener} method throws, so the listener's own
	 * {@code BatchListenerFailedException} is a cause, where the error handler looks for it too.
	 */
	private boolean namesItsRecord(Throwable failure) {
		return ExceptionUtils.indexOfType(failure, BatchListenerFailedException.class) >= 0;
	}

	private Exception deserializationFailure(ConsumerRecord<K, V> record) {
		Exception value = SerializationUtils.getExceptionFromHeader(record,
				KafkaUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER, LOGGER);
		if (value != null) {
			return value;
		}
		Exception key = SerializationUtils.getExceptionFromHeader(record, KafkaUtils.KEY_DESERIALIZER_EXCEPTION_HEADER,
				LOGGER);
		return key != null ? key : new IllegalStateException("Record couldn't be read");
	}

	private void invokeDelegate(List<ConsumerRecord<K, V>> records, @Nullable Acknowledgment acknowledgment,
			@Nullable Consumer<?, ?> consumer) {
		switch (delegateType) {
			case ACKNOWLEDGING_CONSUMER_AWARE -> delegate.onMessage(records, acknowledgment, consumer);
			case ACKNOWLEDGING -> delegate.onMessage(records, acknowledgment);
			case CONSUMER_AWARE -> delegate.onMessage(records, consumer);
			case SIMPLE -> delegate.onMessage(records);
		}
	}
}
