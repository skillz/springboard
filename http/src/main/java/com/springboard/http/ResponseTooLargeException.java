package com.springboard.http;

import java.io.IOException;

/** A response body passed the client's {@code maxResponseSize}. Surfaces as a 502 {@link ApiClientException}. */
class ResponseTooLargeException extends IOException {

	ResponseTooLargeException(long maxBytes) {
		super("response body exceeds " + maxBytes + " bytes");
	}
}
