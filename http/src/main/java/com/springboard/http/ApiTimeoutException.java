package com.springboard.http;

import org.springframework.http.HttpMethod;

import com.springboard.exception.SpringboardException;

import lombok.Getter;

/**
 * An outbound call ran out of time: connecting, waiting for a pooled connection, or waiting for the
 * upstream to send its response. HTTP 504.
 */
@Getter
public class ApiTimeoutException extends SpringboardException {

	private final String clientName;

	public ApiTimeoutException(String clientName, HttpMethod method, String uriTemplate, String detail,
			Throwable cause) {
		super(504, HttpErrorCode.API_TIMEOUT, cause, clientName, method, uriTemplate, detail);
		this.clientName = clientName;
	}
}
