package com.springboard.exception;

/** JSON (de)serialization failed inside {@code DefaultObjectMapper}. HTTP 500; propagate it. */
public class ObjectParserException extends SpringboardException {

	public ObjectParserException(String detail, Throwable cause) {
		super(500, GlobalErrorCode.OBJECT_PARSER_ERROR, cause, detail);
	}
}
