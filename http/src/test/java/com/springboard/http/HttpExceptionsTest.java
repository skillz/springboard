package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class HttpExceptionsTest {

	@Test
	void apiClientException_isA502_withTheUpstreamStatus_andAStackTrace() {
		ApiClientException e = new ApiClientException("payments", HttpMethod.GET, "/items/{id}", 503, "503 down");

		assertThat(e.getHttpStatus()).isEqualTo(502);
		assertThat(e.getErrorCode()).isEqualTo(HttpErrorCode.API_CLIENT_ERROR);
		assertThat(e.getUpstreamStatus()).isEqualTo(503);
		assertThat(e.getClientName()).isEqualTo("payments");
		assertThat(e.getMessage()).isEqualTo("payments GET /items/{id} failed: 503 down");
		assertThat(e.userMessage()).isEqualTo("A service we depend on didn't answer as expected. Please try again.");
		assertThat(e.getStackTrace()).isNotEmpty();
	}

	@Test
	void apiTimeoutException_isA504() {
		ApiTimeoutException e = new ApiTimeoutException("payments", HttpMethod.POST, "/charges", "ReadTimeoutException",
				new RuntimeException("cause"));

		assertThat(e.getHttpStatus()).isEqualTo(504);
		assertThat(e.getErrorCode()).isEqualTo(HttpErrorCode.API_TIMEOUT);
		assertThat(e.getClientName()).isEqualTo("payments");
		assertThat(e.getMessage()).isEqualTo("payments POST /charges timed out: ReadTimeoutException");
		assertThat(e.userMessage()).isEqualTo("A service we depend on took too long to answer. Please try again.");
		assertThat(e.getCause()).hasMessage("cause");
	}

	@Test
	void errorCode_withoutArgs_returnsTheTemplate() {
		assertThat(HttpErrorCode.API_TIMEOUT.format()).isEqualTo("%s %s %s timed out: %s");
	}
}
