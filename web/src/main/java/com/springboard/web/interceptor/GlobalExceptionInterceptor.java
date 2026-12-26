package com.springboard.web.interceptor;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.util.DisconnectedClientHelper;

import com.springboard.data.Response;
import com.springboard.data.ResponseStatus;
import com.springboard.exception.GlobalErrorCode;
import com.springboard.exception.SpringboardException;

import lombok.extern.slf4j.Slf4j;

/**
 * Turns every exception into the standard {@code Response} envelope ({@code s=0}, {@code m}
 * the user message).
 *
 * <p>Any {@link SpringboardException} maps to the status it carries, so a service gets a new
 * status by subclassing, not by writing a handler. Spring MVC's own errors (unknown path,
 * wrong method, unsupported media type, async timeout) keep their status; a 5xx among them gets
 * the generic message. Anything else is a 500. A client that went away mid-response gets nothing
 * written, and is logged at DEBUG: there is no one to answer and nothing to fix.
 *
 * <p>Lowest precedence: a service advice that needs a different body shape declares
 * {@code @Order(Ordered.HIGHEST_PRECEDENCE)} and handles only its own exception types. It must
 * not declare {@code @ExceptionHandler(Exception.class)}; that is this class's job.
 */
@Slf4j
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GlobalExceptionInterceptor {

	@ExceptionHandler(SpringboardException.class)
	public ResponseEntity<Response<?>> handleSpringboardException(SpringboardException e) {
		if (e.getHttpStatus() >= 500) {
			log.error("{}: {}", e.getClass().getSimpleName(), e.getMessage(), e);
		} else {
			log.warn("{}: {}", e.getClass().getSimpleName(), e.getMessage());
		}
		return failure(HttpStatusCode.valueOf(e.getHttpStatus()), e.userMessage());
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<Response<?>> handleInvalidArgument(MethodArgumentNotValidException e) {
		String message = e.getBindingResult().getFieldErrors().stream()
				.findFirst()
				.map(error -> error.getField() + ": " + error.getDefaultMessage())
				.orElse("validation failed");
		log.warn("request validation failed: {}", message);
		return failure(HttpStatus.BAD_REQUEST, message);
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	public ResponseEntity<Response<?>> handleUnreadableBody(HttpMessageNotReadableException e) {
		log.warn("unreadable request body: {}", ExceptionUtils.getMessage(e));
		return failure(HttpStatus.BAD_REQUEST, "The request body could not be read.");
	}

	@ExceptionHandler(Exception.class)
	public ResponseEntity<Response<?>> handleUncaught(Exception e) {
		if (DisconnectedClientHelper.isClientDisconnectedException(e)) {
			log.debug("client disconnected: {}", ExceptionUtils.getMessage(e));
			return null;
		}
		if (e instanceof ErrorResponse errorResponse) {
			HttpStatusCode status = errorResponse.getStatusCode();
			if (status.is5xxServerError()) {
				log.error("request failed with {}: {}", status.value(), ExceptionUtils.getMessage(e));
				return failure(status, GlobalErrorCode.INTERNAL_ERROR.userMessage());
			}
			log.warn("request rejected: {}", ExceptionUtils.getMessage(e));
			return failure(status, errorResponse.getBody().getDetail());
		}
		log.error("unhandled exception: {}", ExceptionUtils.getMessage(e), e);
		return failure(HttpStatus.INTERNAL_SERVER_ERROR, GlobalErrorCode.INTERNAL_ERROR.userMessage());
	}

	private ResponseEntity<Response<?>> failure(HttpStatusCode status, String message) {
		return ResponseEntity.status(status).body(Response.builder()
				.status(ResponseStatus.FAILED)
				.message(message)
				.build());
	}
}
