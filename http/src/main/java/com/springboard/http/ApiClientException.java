package com.springboard.http;

import org.springframework.http.HttpMethod;

import com.springboard.exception.SpringboardException;

import lombok.Getter;

/**
 * An outbound call failed without an answer the caller can use: the upstream returned a status that
 * isn't 2xx and no {@link ApiErrorMapper} claimed it, the connection failed, the body was too large or
 * unreadable. HTTP 502. {@link #getUpstreamStatus()} is the upstream's status, or {@code null} when
 * there was no response.
 */
@Getter
public class ApiClientException extends SpringboardException {

	private final String clientName;
	private final Integer upstreamStatus;

	public ApiClientException(String clientName, HttpMethod method, String uriTemplate, Integer upstreamStatus,
			String detail) {
		this(clientName, method, uriTemplate, upstreamStatus, detail, null);
	}

	public ApiClientException(String clientName, HttpMethod method, String uriTemplate, Integer upstreamStatus,
			String detail, Throwable cause) {
		super(502, HttpErrorCode.API_CLIENT_ERROR, cause, clientName, method, uriTemplate, detail);
		this.clientName = clientName;
		this.upstreamStatus = upstreamStatus;
	}
}
