package com.springboard.exception;

import lombok.RequiredArgsConstructor;

/** Error codes for springboard's own exceptions. Services declare their own {@link ErrorCode} enum. */
@RequiredArgsConstructor
public enum GlobalErrorCode implements ErrorCode {

	MISSING_USER_ID_ERROR("X-User-Id header missing on request",
			"You need to be signed in for this. Please log in and try again."),
	MISSING_IDEMPOTENCY_KEY_ERROR("X-Idempotency-Key header missing on request",
			"This request is missing its retry key. Please try again."),
	OBJECT_PARSER_ERROR("object parser error: %s", Messages.DEFAULT),
	INTERNAL_ERROR("unhandled exception: %s", Messages.DEFAULT);

	private final String debugTemplate;
	private final String userMessage;

	@Override
	public String format(Object... args) {
		return args == null || args.length == 0 ? debugTemplate : String.format(debugTemplate, args);
	}

	@Override
	public String userMessage() {
		return userMessage;
	}

	private static final class Messages {
		static final String DEFAULT = "Well, that didn't go as planned! Try again?";
	}
}
