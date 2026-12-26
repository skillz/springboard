package com.springboard.web.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.springboard.exception.MissingIdempotencyKeyException;
import com.springboard.exception.MissingUserIdException;

class RequestContextTest {

	private final RequestContext context = new RequestContext();

	@Test
	void requireUserId_returnsValue_orThrows403() {
		assertThatThrownBy(context::requireUserId).isInstanceOf(MissingUserIdException.class);

		context.setUserId(42L);

		assertThat(context.requireUserId()).isEqualTo(42L);
	}

	@Test
	void requireIdempotencyKey_returnsValue_orThrows400() {
		assertThatThrownBy(context::requireIdempotencyKey).isInstanceOf(MissingIdempotencyKeyException.class);

		context.setIdempotencyKey("key-1");

		assertThat(context.requireIdempotencyKey()).isEqualTo("key-1");
	}
}
