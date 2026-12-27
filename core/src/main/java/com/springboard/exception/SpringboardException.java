package com.springboard.exception;

import java.util.Arrays;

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
		this(httpStatus, errorCode, (Throwable) null, args);
	}

	/**
	 * A 4xx skips capturing its stack trace: it describes the request, not a bug, and the web layer
	 * logs it without one. A 5xx keeps it. If the error code's template doesn't fit {@code args},
	 * the message falls back to the code and the raw args rather than failing here, which would
	 * turn the intended status into a 500.
	 */
	protected SpringboardException(int httpStatus, ErrorCode errorCode, Throwable cause, Object... args) {
		String message;
		try {
			message = errorCode.format(args);
		} catch (RuntimeException badTemplate) {
			message = errorCode + " " + Arrays.toString(args);
		}
		super(message, cause, true, httpStatus >= 500);
		this.errorCode = errorCode;
		this.httpStatus = httpStatus;
	}

	public String userMessage() {
		return errorCode.userMessage();
	}
}
