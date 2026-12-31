package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import com.springboard.exception.SpringboardException;

import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

class ApiFailureTranslatorTest {

	private final ApiFailureTranslator translator = new ApiFailureTranslator("payments");

	private SpringboardException translate(Throwable cause) {
		return translator.translate(new ResourceAccessException("I/O error on GET request for \"http://h/items/9\"",
				new IOException(cause)), HttpMethod.GET, "/items/{id}");
	}

	@Test
	void connectTimeout_isA504() {
		SpringboardException e = translate(new ConnectTimeoutException("connection timed out after 1000 ms"));

		assertThat(e).isInstanceOf(ApiTimeoutException.class);
		assertThat(e.getHttpStatus()).isEqualTo(504);
		assertThat(e.getMessage())
				.isEqualTo("payments GET /items/{id} timed out: ConnectTimeoutException: connection timed out after 1000 ms");
	}

	@Test
	void responseTimeout_isA504_namedByItsType() {
		SpringboardException e = translate(ReadTimeoutException.INSTANCE);

		assertThat(e).isInstanceOf(ApiTimeoutException.class);
		assertThat(e.getMessage()).isEqualTo("payments GET /items/{id} timed out: ReadTimeoutException");
	}

	@Test
	void poolAcquireTimeout_isA504() {
		assertThat(translate(new PoolAcquireTimeoutException(java.time.Duration.ofSeconds(2)))).isInstanceOf(ApiTimeoutException.class);
	}

	@Test
	void tlsHandshakeTimeout_isA504() {
		SpringboardException e = translate(new SslHandshakeTimeoutException("handshake timed out after 10000ms"));

		assertThat(e).isInstanceOf(ApiTimeoutException.class);
		assertThat(e.getMessage())
				.isEqualTo("payments GET /items/{id} timed out: SslHandshakeTimeoutException: handshake timed out after 10000ms");
	}

	@Test
	void socketTimeout_isA504() {
		assertThat(translate(new SocketTimeoutException("read timed out"))).isInstanceOf(ApiTimeoutException.class);
	}

	@Test
	void fullPendingQueue_isA502_describedByTheRootCause_withoutTheUrl() {
		SpringboardException e = translate(new PoolAcquirePendingLimitException(100));

		assertThat(e).isInstanceOf(ApiClientException.class);
		assertThat(e.getHttpStatus()).isEqualTo(502);
		assertThat(e.getMessage()).startsWith("payments GET /items/{id} failed: PoolAcquirePendingLimitException")
				.doesNotContain("items/9");
	}

	@Test
	void refusedConnection_isA502() {
		SpringboardException e = translate(new ConnectException("Connection refused"));

		assertThat(e).isInstanceOf(ApiClientException.class);
		assertThat(((ApiClientException) e).getUpstreamStatus()).isNull();
		assertThat(e.getMessage()).isEqualTo("payments GET /items/{id} failed: ConnectException: Connection refused");
	}

	@Test
	void oversizedBody_isA502_aboutTheSize() {
		SpringboardException e = translate(new ResponseTooLargeException(10));

		assertThat(e).isInstanceOf(ApiClientException.class);
		assertThat(e.getMessage()).isEqualTo("payments GET /items/{id} failed: response body exceeds 10 bytes");
	}

	@Test
	void failureWithoutCause_isA502_describedByItself() {
		SpringboardException e = translator.translate(new RestClientException("no converter"), HttpMethod.POST, "/items");

		assertThat(e).isInstanceOf(ApiClientException.class);
		assertThat(e.getMessage()).isEqualTo("payments POST /items failed: RestClientException: no converter");
		assertThat(e.getCause()).isInstanceOf(RestClientException.class);
	}

	@Test
	void longRootCauseMessage_isTruncated() {
		SpringboardException e = translate(new IllegalStateException("m".repeat(5_000)));

		assertThat(e.getMessage()).contains("(truncated, 5000 chars)");
	}

	@Test
	void rootCauseWithoutMessage_isNamedByItsType() {
		SpringboardException e = translate(new IllegalStateException());

		assertThat(e.getMessage()).isEqualTo("payments GET /items/{id} failed: IllegalStateException");
	}
}
