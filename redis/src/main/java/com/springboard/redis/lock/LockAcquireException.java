package com.springboard.redis.lock;

import com.springboard.exception.SpringboardException;
import com.springboard.redis.RedisErrorCode;

/** A distributed lock wasn't acquired within its wait time, or the wait was interrupted. HTTP 409. */
public class LockAcquireException extends SpringboardException {

	public LockAcquireException(String detail) {
		super(409, RedisErrorCode.LOCK_ACQUIRE_ERROR, detail);
	}

	public LockAcquireException(String detail, Throwable cause) {
		super(409, RedisErrorCode.LOCK_ACQUIRE_ERROR, cause, detail);
	}
}
