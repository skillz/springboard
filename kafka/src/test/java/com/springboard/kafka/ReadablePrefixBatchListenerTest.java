package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.BatchAcknowledgingConsumerAwareMessageListener;
import org.springframework.kafka.listener.BatchAcknowledgingMessageListener;
import org.springframework.kafka.listener.BatchConsumerAwareMessageListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.KafkaUtils;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.kafka.support.serializer.SerializationUtils;

class ReadablePrefixBatchListenerTest {

	private final List<List<String>> calls = new ArrayList<>();
	private final BatchMessageListener<String, String> recording = records -> calls
			.add(records.stream().map(ConsumerRecord::value).toList());

	@Test
	void batchWithNothingUnreadable_reachesTheListenerUnchanged() {
		List<ConsumerRecord<String, String>> records = List.of(record(0, "A"), record(1, "B"));

		new ReadablePrefixBatchListener<>(recording).onMessage(records);

		assertThat(calls).containsExactly(List.of("A", "B"));
	}

	@Test
	void unreadableRecordInTheMiddle_listenerGetsTheRecordsBeforeIt_thenItIsReportedAsTheFailure() {
		ConsumerRecord<String, String> unreadable = unreadable(2);
		List<ConsumerRecord<String, String>> records = List.of(record(0, "A"), record(1, "B"), unreadable,
				record(3, "C"));

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(recording).onMessage(records))
				.isInstanceOfSatisfying(BatchListenerFailedException.class, failure -> {
					assertThat(failure.getRecord()).isSameAs(unreadable);
					assertThat(failure.getCause()).isInstanceOf(DeserializationException.class);
				});
		assertThat(calls).containsExactly(List.of("A", "B"));
	}

	@Test
	void unreadableFirstRecord_listenerIsNotCalled() {
		ConsumerRecord<String, String> unreadable = unreadable(0);

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(recording).onMessage(List.of(unreadable, record(1, "A"))))
				.isInstanceOfSatisfying(BatchListenerFailedException.class,
						failure -> assertThat(failure.getRecord()).isSameAs(unreadable));
		assertThat(calls).isEmpty();
	}

	@Test
	void listenerFailingOnTheRecordsBefore_isPinnedOnTheFirstRecord() {
		ConsumerRecord<String, String> first = record(0, "A");
		IllegalStateException down = new IllegalStateException("db down");
		BatchMessageListener<String, String> failing = records -> {
			throw down;
		};

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(failing).onMessage(List.of(first, unreadable(1))))
				.isInstanceOfSatisfying(BatchListenerFailedException.class, failure -> {
					assertThat(failure.getRecord()).isSameAs(first);
					assertThat(failure.getCause()).isSameAs(down);
				});
	}

	@Test
	void listenersOwnBatchListenerFailedException_stands() {
		BatchListenerFailedException own = new BatchListenerFailedException("second failed", 1);
		BatchMessageListener<String, String> failing = records -> {
			throw own;
		};

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(failing)
				.onMessage(List.of(record(0, "A"), record(1, "B"), unreadable(2)))).isSameAs(own);
	}

	@Test
	void listenersOwnBatchListenerFailedException_wrappedBySpringsAdapter_stands() {
		BatchListenerFailedException own = new BatchListenerFailedException("second failed", 1);
		ListenerExecutionFailedException wrapped = new ListenerExecutionFailedException("listener threw", own);
		BatchMessageListener<String, String> failing = records -> {
			throw wrapped;
		};

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(failing)
				.onMessage(List.of(record(0, "A"), record(1, "B"), unreadable(2)))).isSameAs(wrapped);
	}

	@Test
	void otherFailureWrappedBySpringsAdapter_isPinnedOnTheFirstRecord() {
		ConsumerRecord<String, String> first = record(0, "A");
		ListenerExecutionFailedException wrapped = new ListenerExecutionFailedException("listener threw",
				new IllegalStateException("db down"));
		BatchMessageListener<String, String> failing = records -> {
			throw wrapped;
		};

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(failing).onMessage(List.of(first, unreadable(1))))
				.isInstanceOfSatisfying(BatchListenerFailedException.class, failure -> {
					assertThat(failure.getRecord()).isSameAs(first);
					assertThat(failure.getCause()).isSameAs(wrapped);
				});
	}

	@Test
	void recordWhoseKeyCouldntBeRead_isReportedAsTheFailure_withTheKeysException() {
		ConsumerRecord<String, String> unreadableKey = new ConsumerRecord<>("orders", 0, 1L, null, "B");
		SerializationUtils.deserializationException(unreadableKey.headers(), "\u0000".getBytes(StandardCharsets.UTF_8),
				new IllegalArgumentException("bad key"), true);

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(recording)
				.onMessage(List.of(record(0, "A"), unreadableKey, record(2, "C"))))
				.isInstanceOfSatisfying(BatchListenerFailedException.class, failure -> {
					assertThat(failure.getRecord()).isSameAs(unreadableKey);
					assertThat(failure.getCause()).isInstanceOfSatisfying(DeserializationException.class,
							cause -> assertThat(cause.isKey()).isTrue());
				});
		assertThat(calls).containsExactly(List.of("A"));
	}

	@Test
	void unreadableMarkerThatCantItselfBeRead_isStillReportedAsTheFailure() {
		ConsumerRecord<String, String> unreadable = new ConsumerRecord<>("orders", 0, 0L, "k", null);
		unreadable.headers().add(KafkaUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER,
				"not a serialized exception".getBytes(StandardCharsets.UTF_8));

		assertThatThrownBy(() -> new ReadablePrefixBatchListener<>(recording).onMessage(List.of(unreadable)))
				.isInstanceOfSatisfying(BatchListenerFailedException.class, failure -> {
					assertThat(failure.getRecord()).isSameAs(unreadable);
					assertThat(failure.getCause()).isInstanceOf(IllegalStateException.class);
				});
	}

	@Test
	void acknowledgingListener_getsTheAcknowledgment() {
		Acknowledgment acknowledgment = mock(Acknowledgment.class);
		List<Object> seen = new ArrayList<>();
		BatchAcknowledgingMessageListener<String, String> listener = (records, ack) -> seen.add(ack);

		new ReadablePrefixBatchListener<>(listener).onMessage(List.of(record(0, "A")), acknowledgment);

		assertThat(seen).containsExactly(acknowledgment);
	}

	@Test
	void consumerAwareListener_getsTheConsumer() {
		Consumer<?, ?> consumer = mock(Consumer.class);
		List<Object> seen = new ArrayList<>();
		BatchConsumerAwareMessageListener<String, String> listener = (records, theConsumer) -> seen.add(theConsumer);

		new ReadablePrefixBatchListener<>(listener).onMessage(List.of(record(0, "A")), consumer);

		assertThat(seen).containsExactly(consumer);
	}

	@Test
	void acknowledgingConsumerAwareListener_getsTheConsumerAndAcknowledgment() {
		List<Object> seen = new ArrayList<>();
		BatchAcknowledgingConsumerAwareMessageListener<String, String> listener = (records, ack, consumer) -> seen
				.add(records.size());

		new ReadablePrefixBatchListener<>(listener).onMessage(List.of(record(0, "A"), record(1, "B")), null, null);

		assertThat(seen).containsExactly(2);
	}

	private ConsumerRecord<String, String> record(long offset, String value) {
		return new ConsumerRecord<>("orders", 0, offset, "k", value);
	}

	private ConsumerRecord<String, String> unreadable(long offset) {
		ConsumerRecord<String, String> record = new ConsumerRecord<>("orders", 0, offset, "k", null);
		SerializationUtils.deserializationException(record.headers(), "{not json".getBytes(StandardCharsets.UTF_8),
				new IllegalArgumentException("not json"), false);
		return record;
	}
}
