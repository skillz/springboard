package com.springboard.exception;

/** The resource does not exist, or belongs to someone else. HTTP 404. */
public class NotFoundException extends SkillzException {

	public NotFoundException(ErrorCode errorCode, Object... args) {
		super(404, errorCode, args);
	}
}
