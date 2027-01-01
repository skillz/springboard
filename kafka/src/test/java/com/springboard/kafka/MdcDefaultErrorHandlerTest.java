package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.util.backoff.FixedBackOff;

import com.springboard.utils.IdGenerator;

class MdcDefaultErrorHandlerTest {

	private final IdGenerator idGenerator = mock(IdGenerator.class);
	private final List<Map<String, String>> mdcAtDeadLetter = new ArrayList<>();
	private final MdcDefaultErrorHandler handler = new MdcDefaultErrorHandler(
			(record, exception) -> mdcAtDeadLetter.add(MDC.getCopyOfContextMap()), new FixedBackOff(0, 0),
			new RecordMdc(idGenerator));
	private final Consumer<?, ?> consumer = mock(Consumer.class);
	private final MessageListenerContainer container = mock(MessageListenerContainer.class);

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void unreadableRecord_isDeadLetteredWithItsContextHeadersInMdc_andTheMdcIsPutBackAfter() {
		MDC.put("outer", "kept");
		ConsumerRecord<String, String> record = unreadable();
		add(record, "X-Req-Id", "req-1");
		add(record, "X-User-Id", "42");

		assertThat(handler.handleOne(failure(), record, consumer, container)).isTrue();

		assertThat(mdcAtDeadLetter).singleElement().satisfies(mdc -> assertThat(mdc)
				.containsEntry("X-Req-Id", "req-1").containsEntry("X-User-Id", "42").containsEntry("outer", "kept"));
		assertThat(MDC.getCopyOfContextMap()).containsExactlyEntriesOf(Map.of("outer", "kept"));
	}

	@Test
	void unreadableRecordWithoutARequestId_getsAFreshOneWhileItIsHandled() {
		when(idGenerator.generateId()).thenReturn("01MINTED");

		handler.handleOne(failure(), unreadable(), consumer, container);

		assertThat(mdcAtDeadLetter).singleElement().satisfies(mdc -> assertThat(mdc).containsEntry("X-Req-Id", "01MINTED"));
		assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
	}

	@Test
	void recordTheInterceptorAlreadyFilled_keepsItsMdc() {
		MDC.put("X-Req-Id", "from-interceptor");
		ConsumerRecord<String, String> record = unreadable();
		add(record, "X-Req-Id", "req-1");

		handler.handleOne(failure(), record, consumer, container);

		assertThat(mdcAtDeadLetter).singleElement().satisfies(mdc -> assertThat(mdc).containsEntry("X-Req-Id", "from-interceptor"));
		assertThat(MDC.get("X-Req-Id")).isEqualTo("from-interceptor");
	}

	@Test
	void remainingRecords_areHandledWithTheFailedRecordsContextHeadersInMdc() {
		ConsumerRecord<String, String> record = unreadable();
		add(record, "X-Req-Id", "req-1");

		handler.handleRemaining(failure(), List.of(record), consumer, container);

		assertThat(mdcAtDeadLetter).singleElement().satisfies(mdc -> assertThat(mdc).containsEntry("X-Req-Id", "req-1"));
		assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
	}

	private DeserializationException failure() {
		return new DeserializationException("not json", "{not json".getBytes(StandardCharsets.UTF_8), false,
				new IllegalArgumentException());
	}

	private ConsumerRecord<String, String> unreadable() {
		return new ConsumerRecord<>("orders", 0, 7L, "k", null);
	}

	private void add(ConsumerRecord<?, ?> record, String key, String value) {
		record.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
	}
}
