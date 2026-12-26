package com.springboard.exception;

/** The caller is missing or not allowed to do this. HTTP 403. */
public class ForbiddenException extends SpringboardException {

	public ForbiddenException(ErrorCode errorCode, Object... args) {
		super(403, errorCode, args);
	}
}
