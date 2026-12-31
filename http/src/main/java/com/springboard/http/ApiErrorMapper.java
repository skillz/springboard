package com.springboard.http;

import org.springframework.http.HttpStatusCode;

/**
 * Turns an upstream response that isn't 2xx into the exception the caller wants to throw.
 *
 * <p>Without one, every such response becomes an {@link ApiClientException} (502), which is right when
 * any failure means "we couldn't get an answer". It is wrong when a 4xx is itself the answer, such as a
 * refused promo code whose reason is in the error body. Returning {@code null} for a status the mapper
 * doesn't handle falls back to {@link ApiClientException}.
 */
@FunctionalInterface
public interface ApiErrorMapper {

	/**
	 * @param status the upstream status (never 2xx)
	 * @param body the response body as text, within the client's size cap; empty when there was none
	 * @return the exception to throw, or {@code null} for the default {@link ApiClientException}
	 */
	RuntimeException map(HttpStatusCode status, String body);
}
