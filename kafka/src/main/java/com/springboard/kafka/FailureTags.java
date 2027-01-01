package com.springboard.kafka;

import java.util.List;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.TimestampedException;

/**
 * The {@code exception} tag of the retry and dead-letter counters: bounded, and the listener's own
 * failure rather than a wrapper. Spring wraps what a listener throws, and a batch listener names its
 * failed record with a {@code BatchListenerFailedException} around the real cause, so the tag is the
 * first exception in the cause chain that is neither, however they nest.
 */
final class FailureTags {

	String exceptionName(Exception exception) {
		if (exception == null) {
			return "none";
		}
		List<Throwable> chain = ExceptionUtils.getThrowableList(exception);
		for (Throwable throwable : chain) {
			if (!isWrapper(throwable)) {
				return throwable.getClass().getSimpleName();
			}
		}
		return chain.getLast().getClass().getSimpleName();
	}

	private boolean isWrapper(Throwable throwable) {
		return throwable instanceof ListenerExecutionFailedException || throwable instanceof BatchListenerFailedException
				|| throwable instanceof TimestampedException;
	}
}
