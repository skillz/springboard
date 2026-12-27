package com.springboard.web.interceptor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.server.ResponseStatusException;

import com.springboard.data.Response;
import com.springboard.exception.GlobalErrorCode;
import com.springboard.exception.SpringboardException;

class GlobalExceptionInterceptorTest {

	private final GlobalExceptionInterceptor interceptor = new GlobalExceptionInterceptor();

	static class ClientClosedException extends SpringboardException {
		ClientClosedException() {
			super(499, GlobalErrorCode.INTERNAL_ERROR, "client closed");
		}
	}

	@Test
	void springboardException_withNonStandardStatus_keepsItInTheEnvelope() {
		ResponseEntity<Response<?>> response = interceptor.handleSpringboardException(new ClientClosedException());

		assertThat(response.getStatusCode().value()).isEqualTo(499);
		assertThat(response.getBody().getMessage()).isEqualTo(GlobalErrorCode.INTERNAL_ERROR.userMessage());
	}

	@Test
	void frameworkError_withNonStandardStatus_keepsItInTheEnvelope() {
		ResponseEntity<Response<?>> response = interceptor.handleUncaught(
				new ResponseStatusException(HttpStatusCode.valueOf(499), "client closed"));

		assertThat(response.getStatusCode().value()).isEqualTo(499);
		assertThat(response.getBody().getMessage()).isEqualTo("client closed");
	}

	@Test
	void framework5xx_keepsItsStatus_withTheGenericMessage() {
		ResponseEntity<Response<?>> timeout = interceptor.handleUncaught(new AsyncRequestTimeoutException());
		ResponseEntity<Response<?>> badGateway = interceptor.handleUncaught(
				new ResponseStatusException(HttpStatus.BAD_GATEWAY, "upstream payments-service refused"));

		assertThat(timeout.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(badGateway.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
		assertThat(badGateway.getBody().getMessage()).isEqualTo(GlobalErrorCode.INTERNAL_ERROR.userMessage());
	}

	@Test
	void unexpectedException_is500() {
		ResponseEntity<Response<?>> response = interceptor.handleUncaught(new IllegalStateException("secret"));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
		assertThat(response.getBody().getMessage()).isEqualTo(GlobalErrorCode.INTERNAL_ERROR.userMessage());
	}

	@Test
	void clientDisconnect_writesNoResponse() {
		assertThat(interceptor.handleUncaught(new AsyncRequestNotUsableException("response not usable"))).isNull();
		assertThat(interceptor.handleUncaught(new IOException("Broken pipe"))).isNull();
	}
}
