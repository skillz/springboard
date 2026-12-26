package com.springboard.exception;

/**
 * The {@code X-User-Id} header was absent or not numeric on an endpoint that needs the
 * caller's identity. Thrown by {@code RequestContext.requireUserId()}; don't throw it by hand.
 */
public class MissingUserIdException extends ForbiddenException {

	public MissingUserIdException() {
		super(GlobalErrorCode.MISSING_USER_ID_ERROR);
	}
}
