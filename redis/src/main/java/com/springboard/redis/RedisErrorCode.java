package com.springboard.redis;

import com.springboard.exception.ErrorCode;

import lombok.RequiredArgsConstructor;

/** Error codes for springboard-redis's own exceptions. */
@RequiredArgsConstructor
public enum RedisErrorCode implements ErrorCode {

	LOCK_ACQUIRE_ERROR("lock acquire failed: %s", "Someone else is working on this right now. Please try again.");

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
