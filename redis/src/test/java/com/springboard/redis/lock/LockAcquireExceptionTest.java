package com.springboard.redis.lock;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.springboard.redis.RedisErrorCode;

class LockAcquireExceptionTest {

	@Test
	void is409_withTheLockErrorCode_andKeepsTheCause() {
		IllegalStateException cause = new IllegalStateException("cause");

		LockAcquireException plain = new LockAcquireException("lock Lock:x not acquired");
		LockAcquireException withCause = new LockAcquireException("interrupted", cause);

		assertThat(plain.getHttpStatus()).isEqualTo(409);
		assertThat(plain.getErrorCode()).isEqualTo(RedisErrorCode.LOCK_ACQUIRE_ERROR);
		assertThat(plain.getMessage()).isEqualTo("lock acquire failed: lock Lock:x not acquired");
		assertThat(withCause.getCause()).isSameAs(cause);
		assertThat(RedisErrorCode.LOCK_ACQUIRE_ERROR.userMessage()).isNotBlank();
		assertThat(RedisErrorCode.LOCK_ACQUIRE_ERROR.format()).isEqualTo("lock acquire failed: %s");
	}
}
