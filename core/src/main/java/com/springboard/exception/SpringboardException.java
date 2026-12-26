package com.springboard.exception;

import lombok.Getter;

/**
 * Base for every exception a service throws on purpose. It carries the
 * {@link ErrorCode} and the HTTP status it maps to, so springboard-web turns any subclass
 * into the standard error envelope without a handler per type: a service that needs a 409
 * extends this with {@code 409} and is done.
 *
 * <p>{@code getMessage()} is the debug string (logged); {@link #userMessage()} is what the
 * client sees.
 */
@Getter
public abstract class SpringboardException extends RuntimeException {

	private final transient ErrorCode errorCode;
	private final int httpStatus;

	protected SpringboardException(int httpStatus, ErrorCode errorCode, Object... args) {
		super(errorCode.format(args));
		this.errorCode = errorCode;
		this.httpStatus = httpStatus;
	}

	protected SpringboardException(int httpStatus, ErrorCode errorCode, Throwable cause, Object... args) {
		super(errorCode.format(args), cause);
		this.errorCode = errorCode;
		this.httpStatus = httpStatus;
	}

	public String userMessage() {
		return errorCode.userMessage();
	}
}
