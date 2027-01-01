package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.springboard.context.CustomHeaders;
import com.springboard.utils.IdGenerator;

class MdcRecordInterceptorTest {

	private final IdGenerator idGenerator = mock(IdGenerator.class);
	private final MdcRecordInterceptor interceptor = new MdcRecordInterceptor(idGenerator);
	@SuppressWarnings("unchecked")
	private final Consumer<Object, Object> consumer = mock(Consumer.class);

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void everyContextHeaderOnTheRecord_isInMdcDuringTheListener_andGoneAfter() {
		ConsumerRecord<Object, Object> record = record();
		for (CustomHeaders header : CustomHeaders.values()) {
			add(record, header.getKey(), "v-" + header.ordinal());
		}

		interceptor.intercept(record, consumer);

		for (CustomHeaders header : CustomHeaders.values()) {
			assertThat(MDC.get(header.getKey())).isEqualTo("v-" + header.ordinal());
		}
		interceptor.afterRecord(record, consumer);
		assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
	}

	@Test
	void recordWithoutRequestId_getsAFreshOne() {
		when(idGenerator.generateId()).thenReturn("01MINTED");
		ConsumerRecord<Object, Object> record = record();

		interceptor.intercept(record, consumer);

		assertThat(MDC.get("X-Req-Id")).isEqualTo("01MINTED");
		interceptor.afterRecord(record, consumer);
		assertThat(MDC.get("X-Req-Id")).isNull();
	}

	@Test
	void requestIdOutsideTheRules_isReplaced() {
		when(idGenerator.generateId()).thenReturn("01MINTED");
		ConsumerRecord<Object, Object> record = record();
		add(record, "X-Req-Id", "not allowed");

		interceptor.intercept(record, consumer);

		assertThat(MDC.get("X-Req-Id")).isEqualTo("01MINTED");
	}

	@Test
	void valueTooLongOrWithControlCharacter_isNotPutInMdc() {
		ConsumerRecord<Object, Object> record = record();
		add(record, "X-Req-Id", "req-1");
		add(record, "X-City", "a".repeat(257));
		add(record, "X-Region", "line\rbreak");

		interceptor.intercept(record, consumer);

		assertThat(MDC.get("X-City")).isNull();
		assertThat(MDC.get("X-Region")).isNull();
		assertThat(MDC.get("X-Req-Id")).isEqualTo("req-1");
	}

	@Test
	void lastHeaderOfAKey_wins() {
		ConsumerRecord<Object, Object> record = record();
		add(record, "X-User-Id", "1");
		add(record, "X-User-Id", "2");

		interceptor.intercept(record, consumer);

		assertThat(MDC.get("X-User-Id")).isEqualTo("2");
	}

	@Test
	void valuesAlreadyInMdc_areKept_andRestoredAfter() {
		MDC.put("X-Req-Id", "outer");
		MDC.put("other", "untouched");
		ConsumerRecord<Object, Object> record = record();
		add(record, "X-Req-Id", "from-record");
		add(record, "X-User-Id", "42");

		interceptor.intercept(record, consumer);
		assertThat(MDC.get("X-Req-Id")).isEqualTo("outer");
		assertThat(MDC.get("X-User-Id")).isEqualTo("42");

		interceptor.afterRecord(record, consumer);
		assertThat(MDC.get("X-Req-Id")).isEqualTo("outer");
		assertThat(MDC.get("X-User-Id")).isNull();
		assertThat(MDC.get("other")).isEqualTo("untouched");
	}

	@Test
	void keysTheListenerAdds_areGoneAfterTheRecord_soTheyDontReachTheNextOne() {
		MDC.put("outer", "kept");
		ConsumerRecord<Object, Object> record = record();
		add(record, "X-Req-Id", "req-1");

		interceptor.intercept(record, consumer);
		MDC.put("orderId", "o-1");
		MDC.put("outer", "changed by the listener");
		interceptor.afterRecord(record, consumer);

		assertThat(MDC.getCopyOfContextMap()).containsExactlyEntriesOf(Map.of("outer", "kept"));
	}

	@Test
	void afterRecordWithoutIntercept_changesNothing() {
		MDC.put("X-Req-Id", "outer");

		interceptor.afterRecord(record(), consumer);

		assertThat(MDC.get("X-Req-Id")).isEqualTo("outer");
	}

	@Test
	void interceptReturnsTheSameRecord() {
		ConsumerRecord<Object, Object> record = record();
		add(record, "X-Req-Id", "req-1");

		assertThat(interceptor.intercept(record, consumer)).isSameAs(record);
		interceptor.afterRecord(record, consumer);
	}

	private ConsumerRecord<Object, Object> record() {
		return new ConsumerRecord<>("orders", 0, 7L, "k", "v");
	}

	private void add(ConsumerRecord<?, ?> record, String key, String value) {
		record.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
	}
}
