package com.springboard.http;

import java.io.IOException;

import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import com.springboard.context.CustomHeaders;

import lombok.extern.slf4j.Slf4j;

/**
 * Copies every {@link CustomHeaders} entry from the calling thread's MDC onto the outbound request,
 * so the request id, user, tenant, idempotency key, device and location headers reach the upstream.
 * A header the caller set on the request is kept as is; a header with no MDC value isn't sent, and
 * neither is one whose MDC value HTTP doesn't allow in a header (a line break, say), so a bad context
 * value can't fail the call.
 *
 * <p>An interceptor rather than a request initializer: RestClient runs initializers before it adds
 * the caller's headers, so the caller's value would be sent alongside this one.
 */
@Slf4j
class CustomHeadersInterceptor implements ClientHttpRequestInterceptor {

	@Override
	public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
			throws IOException {
		HttpHeaders headers = request.getHeaders();
		for (CustomHeaders header : CustomHeaders.values()) {
			String key = header.getKey();
			String value = MDC.get(key);
			if (value == null || headers.containsHeader(key)) {
				continue;
			}
			if (HeaderRules.isValid(key, value)) {
				headers.set(key, value);
			} else {
				log.warn("{} not sent: its MDC value has a character HTTP doesn't allow in a header", key);
			}
		}
		return execution.execute(request, body);
	}
}
