package com.springboard.http;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpHeaders;

/** Keeps credentials and unbounded upstream bodies out of log lines and exception messages. */
final class LogRedaction {

	/** Longest upstream error body kept in a log line or exception message. */
	static final int MAX_BODY_CHARS = 512;

	static final String REDACTED = "<redacted>";

	private static final Set<String> SENSITIVE_HEADERS = Set.of(
			"authorization", "proxy-authorization", "cookie", "set-cookie",
			"x-api-key", "api-key", "x-auth-token", "token");

	private LogRedaction() {
	}

	/** The headers with credential values replaced, names kept. Header names match case-insensitively. */
	public static Map<String, String> headers(HttpHeaders headers) {
		Map<String, String> safe = new LinkedHashMap<>();
		headers.forEach((name, values) -> safe.put(name,
				SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT)) ? REDACTED : String.join(",", values)));
		return safe;
	}

	/** The body cut to {@link #MAX_BODY_CHARS}, marked when cut so nobody reads it as whole. */
	public static String truncate(String body) {
		if (body.length() <= MAX_BODY_CHARS) {
			return body;
		}
		return body.substring(0, MAX_BODY_CHARS) + "…(truncated, " + body.length() + " chars)";
	}
}
