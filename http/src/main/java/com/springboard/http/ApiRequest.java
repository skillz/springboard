package com.springboard.http;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;
import org.springframework.web.client.RestClientException;

import com.google.common.base.Preconditions;

import lombok.extern.slf4j.Slf4j;

/**
 * One outbound call, built fluently and run by {@link #retrieve(Class)}, {@link #retrieve(ParameterizedTypeReference)}
 * or {@link #send()}. Not reusable and not thread-safe: build a new one per call.
 *
 * <p>Outcomes: a 2xx returns the body; any other status throws what the {@link #errorMapper(ApiErrorMapper)}
 * returns, else a 502 {@link ApiClientException} carrying the upstream status and the first 512 characters
 * of its body. An error body is read up to 64 KB (or {@code maxResponseSize}, if smaller). A timeout throws a 504 {@link ApiTimeoutException}; any other failure without a response
 * a 502. Redirects are not followed, so a 3xx is a failure too.
 */
@Slf4j
public class ApiRequest {

	private final String clientName;
	private final RestClient restClient;
	private final ApiFailureTranslator failures;
	private final HttpMethod method;
	private final String uriTemplate;
	private final Object[] uriVariables;
	private final int errorBodyLimit;
	private final HttpHeaders headers = new HttpHeaders();
	private Object body;
	private Duration timeout;
	private ApiErrorMapper errorMapper;
	private HttpStatusCode status;

	ApiRequest(String clientName, RestClient restClient, ApiFailureTranslator failures, HttpMethod method,
			int errorBodyLimit, String uriTemplate, Object... uriVariables) {
		this.clientName = clientName;
		this.restClient = restClient;
		this.failures = failures;
		this.method = method;
		this.uriTemplate = uriTemplate;
		this.uriVariables = uriVariables;
		this.errorBodyLimit = errorBodyLimit;
	}

	/**
	 * Sets a header. A {@link com.springboard.context.CustomHeaders} entry set here replaces the MDC value.
	 * A name or value HTTP doesn't allow (a line break, say) throws {@link IllegalArgumentException}.
	 */
	public ApiRequest header(String name, String value) {
		Preconditions.checkArgument(HeaderRules.isValid(name, value),
				"header %s has a character HTTP doesn't allow in a header", name);
		headers.set(name, value);
		return this;
	}

	public ApiRequest headers(Map<String, String> values) {
		values.forEach(this::header);
		return this;
	}

	/** The request body, written as JSON unless a {@code Content-Type} header says otherwise. */
	public ApiRequest body(Object body) {
		this.body = body;
		return this;
	}

	/**
	 * Replaces the client's response timeout for this call only: the longest wait for the upstream to
	 * send its response, and between reads of it. Shorter or longer than the client's default.
	 */
	public ApiRequest timeout(Duration timeout) {
		Preconditions.checkArgument(timeout != null && timeout.toMillis() >= 1, "timeout must be at least 1 ms");
		this.timeout = timeout;
		return this;
	}

	public ApiRequest errorMapper(ApiErrorMapper errorMapper) {
		this.errorMapper = errorMapper;
		return this;
	}

	/** Runs the call and reads a 2xx body as {@code type}; {@code null} when the body is empty. */
	public <T> T retrieve(Class<T> type) {
		return execute(response -> response.bodyTo(type));
	}

	/** Runs the call and reads a 2xx body as a generic type, e.g. {@code new ParameterizedTypeReference<List<Item>>() {}}. */
	public <T> T retrieve(ParameterizedTypeReference<T> type) {
		return execute(response -> response.bodyTo(type));
	}

	/** Runs the call and discards a 2xx body, read through so the connection can be reused. */
	public void send() {
		execute(response -> {
			response.getBody().transferTo(OutputStream.nullOutputStream());
			return null;
		});
	}

	private <T> T execute(BodyReader<T> reader) {
		long start = System.nanoTime();
		try {
			// Bound even when null, so a call made inside this one (from an errorMapper, say) never inherits it.
			T result = ScopedValue.where(PerCallTimeoutRequestFactory.RESPONSE_TIMEOUT, timeout).call(() -> exchange(reader));
			logOutcome(start, status);
			return result;
		} catch (RestClientException | InvalidMediaTypeException e) {
			logOutcome(start, e);
			throw failures.translate(e, method, uriTemplate);
		} catch (RuntimeException e) {
			logOutcome(start, e);
			throw e;
		}
	}

	private <T> T exchange(BodyReader<T> reader) {
		RestClient.RequestBodySpec spec = restClient.method(method)
				.uri(uriTemplate, uriVariables)
				.headers(h -> h.addAll(headers));
		if (body != null) {
			spec.body(body);
		}
		return spec.exchange((request, response) -> read(response, reader), true);
	}

	private <T> T read(ConvertibleClientHttpResponse response, BodyReader<T> reader) throws IOException {
		status = response.getStatusCode();
		if (status.is2xxSuccessful()) {
			try {
				return reader.read(response);
			} catch (IOException | RuntimeException failed) {
				discardConnection(response);
				throw failed;
			}
		}
		byte[] errorBytes = response.getBody().readNBytes(errorBodyLimit);
		if (errorBytes.length == errorBodyLimit) {
			discardConnection(response);
		}
		String errorBody = new String(errorBytes, charsetOf(response.getHeaders()));
		RuntimeException mapped = errorMapper == null ? null : errorMapper.map(status, errorBody);
		if (mapped != null) {
			throw mapped;
		}
		throw new ApiClientException(clientName, method, uriTemplate, status.value(),
				status.value() + " " + LogRedaction.truncate(errorBody));
	}

	/**
	 * Closing a response reads out a short remainder so the connection can be reused, which waits on an
	 * upstream that has stalled. After a failed read, or with more error body to come, the connection is
	 * dropped instead.
	 */
	private void discardConnection(ConvertibleClientHttpResponse response) {
		try {
			response.getBody().close();
		} catch (IOException | RuntimeException alreadyGone) {
			// the connection is dropped either way
		}
	}

	/** UTF-8 unless the response names a charset, and when the header doesn't parse: the body still reaches the mapper. */
	private Charset charsetOf(HttpHeaders responseHeaders) {
		try {
			MediaType contentType = responseHeaders.getContentType();
			return contentType == null || contentType.getCharset() == null ? StandardCharsets.UTF_8 : contentType.getCharset();
		} catch (InvalidMediaTypeException unparseable) {
			return StandardCharsets.UTF_8;
		}
	}

	private void logOutcome(long start, Object outcome) {
		if (log.isDebugEnabled()) {
			log.debug("{} {} {} -> {} in {} ms, headers={}", clientName, method, uriTemplate,
					outcome instanceof Throwable failure ? failure.toString() : outcome,
					(System.nanoTime() - start) / 1_000_000, LogRedaction.headers(headers));
		}
	}

	@FunctionalInterface
	private interface BodyReader<T> {
		T read(ConvertibleClientHttpResponse response) throws IOException;
	}
}
