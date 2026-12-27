package com.springboard.web.interceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.MDC;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import com.springboard.context.CustomHeaders;
import com.springboard.utils.IdGenerator;
import com.springboard.web.context.RequestContext;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Fills {@link RequestContext} and MDC from the inbound {@link CustomHeaders} before any
 * controller runs, echoes {@code X-Req-Id} on the response (minting one when absent), and
 * clears MDC when the request ends.
 *
 * <p>At DEBUG it also logs each request with the first 2 KB of its body. Bodies carry personal
 * data, so this stays at DEBUG; at INFO the request is not buffered at all.
 */
@Slf4j
@RequiredArgsConstructor
public class RequestInterceptor extends OncePerRequestFilter {

	static final String CLIENT_IP_MDC_KEY = "clientIp";
	/** The request's MDC, kept so its async and error redispatches log with the same ids. */
	static final String MDC_ATTRIBUTE = RequestInterceptor.class.getName() + ".MDC";

	/** A logged body waits in the async log queue until written, so only its first 2 KB are kept. */
	static final int MAX_LOGGED_BODY_BYTES = 2048;
	private static final String FORWARDED_HEADER = "Forwarded";
	private static final String FORWARDED_FOR_DIRECTIVE = "for=";
	private static final List<String> BODY_LOG_EXCLUDED_PATHS = List.of("/actuator/**", "/health", "/ready");
	/** Fits UUIDs, ULIDs and typical gateway ids; anything else is replaced, so it can't bloat or forge log lines. */
	private static final int MAX_REQUEST_ID_LENGTH = 64;
	/** MDC lands in every log line of the request, so a header value is cut to this many characters there. */
	static final int MAX_MDC_VALUE_LENGTH = 256;
	private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("[A-Za-z0-9._:-]+");

	private final AntPathMatcher pathMatcher = new AntPathMatcher();
	private final RequestContext requestContext;
	private final IdGenerator idGenerator;

	/** Async and error dispatches run with the request's MDC, so their log lines carry its ids. */
	@Override
	protected boolean shouldNotFilterAsyncDispatch() {
		return false;
	}

	@Override
	protected boolean shouldNotFilterErrorDispatch() {
		return false;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		if (request.getAttribute(MDC_ATTRIBUTE) instanceof Map<?, ?> snapshot) {
			redispatchWithMdc(request, response, filterChain, snapshot);
			return;
		}
		boolean logBody = log.isDebugEnabled() && !isExcludedFromBodyLog(request.getRequestURI());
		HttpServletRequest effectiveRequest = logBody
				? new ContentCachingRequestWrapper(request, MAX_LOGGED_BODY_BYTES + 1)
				: request;
		try {
			populateIdentityHeaders(request, response);
			populateContextHeaders(request);
			request.setAttribute(MDC_ATTRIBUTE, MDC.getCopyOfContextMap());
			filterChain.doFilter(effectiveRequest, response);
		} finally {
			if (logBody) {
				logIncomingRequest((ContentCachingRequestWrapper) effectiveRequest);
			}
			MDC.clear();
		}
	}

	@SuppressWarnings("unchecked")
	private void redispatchWithMdc(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain,
			Map<?, ?> snapshot) throws ServletException, IOException {
		try {
			MDC.setContextMap((Map<String, String>) snapshot);
			filterChain.doFilter(request, response);
		} finally {
			MDC.clear();
		}
	}

	private void populateIdentityHeaders(HttpServletRequest request, HttpServletResponse response) {
		String callerRequestId = request.getHeader(CustomHeaders.REQUEST_ID_HEADER.getKey());
		String requestId = isAcceptableRequestId(callerRequestId) ? callerRequestId : idGenerator.generateId();
		Long userId = parseId(request.getHeader(CustomHeaders.USER_ID_HEADER.getKey()));
		Long tenantId = parseId(request.getHeader(CustomHeaders.TENANT_ID_HEADER.getKey()));
		String idempotencyKey = StringUtils.trimToNull(request.getHeader(CustomHeaders.IDEMPOTENCY_KEY.getKey()));
		String ipAddress = resolveClientIp(request);

		MDC.put(CustomHeaders.REQUEST_ID_HEADER.getKey(), requestId);
		putIfPresent(CustomHeaders.USER_ID_HEADER.getKey(), userId == null ? null : String.valueOf(userId));
		putIfPresent(CustomHeaders.TENANT_ID_HEADER.getKey(), tenantId == null ? null : String.valueOf(tenantId));
		putIfPresent(CustomHeaders.IDEMPOTENCY_KEY.getKey(), idempotencyKey);
		putIfPresent(CLIENT_IP_MDC_KEY, ipAddress);

		response.setHeader(CustomHeaders.REQUEST_ID_HEADER.getKey(), requestId);

		requestContext.setRequestId(requestId);
		requestContext.setUserId(userId);
		requestContext.setTenantId(tenantId);
		requestContext.setIdempotencyKey(idempotencyKey);
		requestContext.setIpAddress(ipAddress);
	}

	/** Device and location headers: stored verbatim in RequestContext and mirrored, capped, into MDC. */
	private void populateContextHeaders(HttpServletRequest request) {
		for (CustomHeaders header : CustomHeaders.values()) {
			String value = request.getHeader(header.getKey());
			if (header.getGroup() == CustomHeaders.Group.IDENTITY || StringUtils.isBlank(value)) {
				continue;
			}
			switch (header.getGroup()) {
				case DEVICE -> requestContext.putDeviceContext(header, value);
				case LOCATION -> requestContext.putLocationContext(header, value);
			}
			MDC.put(header.getKey(), StringUtils.truncate(value, MAX_MDC_VALUE_LENGTH));
		}
	}

	/** A caller-sent request id is kept only when short and made of safe characters. */
	private boolean isAcceptableRequestId(String requestId) {
		return requestId != null
				&& requestId.length() <= MAX_REQUEST_ID_LENGTH
				&& REQUEST_ID_PATTERN.matcher(requestId).matches();
	}

	/** A numeric id header as {@code Long}; absent, non-numeric or out-of-range reads {@code null}. */
	private Long parseId(String raw) {
		if (!StringUtils.isNumeric(raw)) {
			return null;
		}
		try {
			return Long.valueOf(raw);
		} catch (NumberFormatException outOfRange) {
			return null;
		}
	}

	private void putIfPresent(String key, String value) {
		if (value != null) {
			MDC.put(key, StringUtils.truncate(value, MAX_MDC_VALUE_LENGTH));
		}
	}

	/**
	 * Prefers the RFC 7239 {@code Forwarded} header's {@code for=} directive and falls back to
	 * the transport address. {@code X-Forwarded-For} is deliberately not read: behind a load
	 * balancer it can carry an internal hop rather than the client.
	 */
	private String resolveClientIp(HttpServletRequest request) {
		String forwardedFor = parseForwardedFor(request.getHeader(FORWARDED_HEADER));
		return forwardedFor != null ? forwardedFor : StringUtils.trimToNull(request.getRemoteAddr());
	}

	/** Reads {@code for=} from the first (left-most) element, e.g. {@code for=203.0.113.4;proto=https}. */
	private String parseForwardedFor(String forwarded) {
		if (StringUtils.isBlank(forwarded)) {
			return null;
		}
		String firstElement = StringUtils.substringBefore(forwarded, ",");
		for (String directive : StringUtils.split(firstElement, ';')) {
			String trimmed = directive.trim();
			if (StringUtils.startsWithIgnoreCase(trimmed, FORWARDED_FOR_DIRECTIVE)) {
				return normalizeForwardedFor(
						StringUtils.strip(trimmed.substring(FORWARDED_FOR_DIRECTIVE.length()).trim(), "\""));
			}
		}
		return null;
	}

	/** Strips IPv6 brackets and an IPv4 port; obfuscated identifiers ({@code unknown}, {@code _x}) give null. */
	private String normalizeForwardedFor(String value) {
		if (StringUtils.isBlank(value) || value.equalsIgnoreCase("unknown") || value.startsWith("_")) {
			return null;
		}
		if (value.startsWith("[")) {
			return StringUtils.trimToNull(StringUtils.substringBetween(value, "[", "]"));
		}
		if (StringUtils.countMatches(value, ":") == 1) {
			return StringUtils.substringBefore(value, ":");
		}
		return value;
	}

	private boolean isExcludedFromBodyLog(String uri) {
		return BODY_LOG_EXCLUDED_PATHS.stream().anyMatch(pattern -> pathMatcher.match(pattern, uri));
	}

	private void logIncomingRequest(ContentCachingRequestWrapper request) {
		byte[] content = request.getContentAsByteArray();
		if (content.length == 0) {
			log.debug("Incoming request: {} {}", request.getMethod(), request.getRequestURI());
			return;
		}
		boolean cut = content.length > MAX_LOGGED_BODY_BYTES;
		String body = new String(content, 0, Math.min(content.length, MAX_LOGGED_BODY_BYTES), StandardCharsets.UTF_8)
				.replaceAll("\\s+", " ");
		log.debug("Incoming request: {} {} | Body: {}{}", request.getMethod(), request.getRequestURI(), body,
				cut ? " ...(cut at " + MAX_LOGGED_BODY_BYTES + " bytes)" : "");
	}
}
