package com.springboard.exception;

/**
 * The {@code X-Idempotency-Key} header was absent or blank on a write that needs safe
 * retries. Thrown by {@code RequestContext.requireIdempotencyKey()}; don't throw it by hand.
 */
public class MissingIdempotencyKeyException extends ValidationException {

	public MissingIdempotencyKeyException() {
		super(GlobalErrorCode.MISSING_IDEMPOTENCY_KEY_ERROR);
	}
}
