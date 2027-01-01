package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.TimestampedException;

class FailureTagsTest {

	private final FailureTags tags = new FailureTags();

	@Test
	void noException_isTaggedNone() {
		assertThat(tags.exceptionName(null)).isEqualTo("none");
	}

	@Test
	void listenersOwnException_isTheTag_underAnyNestingOfSpringsWrappers() {
		IllegalStateException own = new IllegalStateException("db down");

		assertThat(tags.exceptionName(own)).isEqualTo("IllegalStateException");
		assertThat(tags.exceptionName(new TimestampedException(new ListenerExecutionFailedException("wrapped",
				new BatchListenerFailedException("named", own, 0))))).isEqualTo("IllegalStateException");
	}

	@Test
	void chainOfWrappersOnly_isTaggedWithTheInnermost() {
		assertThat(tags.exceptionName(new ListenerExecutionFailedException("wrapped",
				new BatchListenerFailedException("named without a cause", 0)))).isEqualTo("BatchListenerFailedException");
	}
}
