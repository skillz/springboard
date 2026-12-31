package com.springboard.http;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

import org.springframework.http.HttpMethod;

import com.springboard.exception.SpringboardException;

import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import lombok.RequiredArgsConstructor;

/**
 * Turns RestClient's exception for a call that got no usable response into springboard's (also a
 * response header that doesn't parse): a timeout anywhere in the cause chain (connect, TLS handshake,
 * pool acquire, request write, response) is a 504 {@link ApiTimeoutException}; anything else (refused connection,
 * full pending queue, dropped connection, oversized or unreadable body) is a 502
 * {@link ApiClientException}, described by its root cause.
 */
@RequiredArgsConstructor
class ApiFailureTranslator {

	private final String clientName;

	SpringboardException translate(RuntimeException failure, HttpMethod method, String uriTemplate) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof ResponseTooLargeException) {
				return new ApiClientException(clientName, method, uriTemplate, null, cause.getMessage(), failure);
			}
			if (isTimeout(cause)) {
				return new ApiTimeoutException(clientName, method, uriTemplate, describe(cause), failure);
			}
		}
		return new ApiClientException(clientName, method, uriTemplate, null, describe(rootCause(failure)), failure);
	}

	/** RestClient's own message repeats the expanded URL, ids included; the root cause says what went wrong. */
	private Throwable rootCause(Throwable failure) {
		Throwable root = failure;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		return root;
	}

	/**
	 * Netty's read timeout carries no message, and its connect and TLS handshake timeouts and the pool's
	 * acquire timeout extend different JDK types, so each is matched by type.
	 */
	private boolean isTimeout(Throwable cause) {
		return cause instanceof TimeoutException
				|| cause instanceof io.netty.handler.timeout.TimeoutException
				|| cause instanceof ConnectTimeoutException
				|| cause instanceof SslHandshakeTimeoutException
				|| cause instanceof SocketTimeoutException;
	}

	private String describe(Throwable cause) {
		return cause.getMessage() == null ? cause.getClass().getSimpleName()
				: cause.getClass().getSimpleName() + ": " + LogRedaction.truncate(cause.getMessage());
	}
}
