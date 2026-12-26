package com.springboard.exception;

/**
 * The request is well-formed but semantically rejected: a missing conditional field, an
 * amount out of bounds, a spent idempotency key. HTTP 400.
 */
public class ValidationException extends SpringboardException {

	public ValidationException(ErrorCode errorCode, Object... args) {
		super(400, errorCode, args);
	}
}
