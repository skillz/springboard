package com.springboard.http;

import com.springboard.exception.ErrorCode;

import lombok.RequiredArgsConstructor;

/** Error codes for springboard-http's own exceptions. */
@RequiredArgsConstructor
public enum HttpErrorCode implements ErrorCode {

	API_CLIENT_ERROR("%s %s %s failed: %s", "A service we depend on didn't answer as expected. Please try again."),
	API_TIMEOUT("%s %s %s timed out: %s", "A service we depend on took too long to answer. Please try again.");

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
}
