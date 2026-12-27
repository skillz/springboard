package com.springboard.web.interceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.WebUtils;

import com.springboard.context.CustomHeaders;
import com.springboard.utils.IdGenerator;
import com.springboard.web.context.RequestContext;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;

class RequestInterceptorTest {

	private final RequestContext requestContext = new RequestContext();
	private final IdGenerator idGenerator = mock(IdGenerator.class);
	private final RequestInterceptor interceptor = new RequestInterceptor(requestContext, idGenerator);

	@BeforeEach
	void setUp() {
		when(idGenerator.generateId()).thenReturn("minted-id");
	}

	private MockHttpServletResponse run(MockHttpServletRequest request) throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		interceptor.doFilter(request, response, new MockFilterChain());
		return response;
	}

	private String resolveIp(MockHttpServletRequest request) throws Exception {
		run(request);
		return requestContext.getIpAddress();
	}

	@Test
	void requestId_mintedWhenAbsent_andEchoed() throws Exception {
		MockHttpServletResponse response = run(new MockHttpServletRequest());

		assertThat(requestContext.getRequestId()).isEqualTo("minted-id");
		assertThat(response.getHeader("X-Req-Id")).isEqualTo("minted-id");
	}

	@Test
	void requestId_callerValueKept() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("X-Req-Id", "from-gateway");

		MockHttpServletResponse response = run(request);

		assertThat(requestContext.getRequestId()).isEqualTo("from-gateway");
		assertThat(response.getHeader("X-Req-Id")).isEqualTo("from-gateway");
		verify(idGenerator, never()).generateId();
	}

	@Test
	void requestId_callerValueUpTo64SafeCharsKept() throws Exception {
		String uuid = "3f2b8c1e-9a4d-4e7f-b6c2-1d5e8f9a0b3c";
		String sixtyFour = "a".repeat(64);
		String gatewayStyle = "gw-1.67891233:abcdef012345_span";

		for (String id : new String[] { uuid, sixtyFour, gatewayStyle }) {
			MockHttpServletRequest request = new MockHttpServletRequest();
			request.addHeader("X-Req-Id", id);
			run(request);
			assertThat(requestContext.getRequestId()).as(id).isEqualTo(id);
		}
	}

	@Test
	void requestId_replacedWhenTooLongUnsafeOrBlank() throws Exception {
		for (String id : new String[] { "a".repeat(65), "id with spaces", "id\twith\ttab", "fake] [ERROR", "id<script>", "   " }) {
			MockHttpServletRequest request = new MockHttpServletRequest();
			request.addHeader("X-Req-Id", id);

			MockHttpServletResponse response = run(request);

			assertThat(requestContext.getRequestId()).as(id).isEqualTo("minted-id");
			assertThat(response.getHeader("X-Req-Id")).as(id).isEqualTo("minted-id");
		}
	}

	@Test
	void userId_parsedWhenNumeric_nullOtherwise() throws Exception {
		MockHttpServletRequest numeric = new MockHttpServletRequest();
		numeric.addHeader("X-User-Id", "42");
		run(numeric);
		assertThat(requestContext.getUserId()).isEqualTo(42L);

		MockHttpServletRequest garbage = new MockHttpServletRequest();
		garbage.addHeader("X-User-Id", "not-a-number");
		run(garbage);
		assertThat(requestContext.getUserId()).isNull();
	}

	@Test
	void userIdAndTenantId_outOfLongRange_readNull_insteadOfFailingTheRequest() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("X-User-Id", "99999999999999999999");
		request.addHeader("X-Tenant-Id", "9223372036854775808");

		run(request);

		assertThat(requestContext.getUserId()).isNull();
		assertThat(requestContext.getTenantId()).isNull();
	}

	@Test
	void userId_atLongMax_isKept() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("X-User-Id", String.valueOf(Long.MAX_VALUE));

		run(request);

		assertThat(requestContext.getUserId()).isEqualTo(Long.MAX_VALUE);
	}

	@Test
	void tenantId_parsedWhenNumeric_nullOtherwise() throws Exception {
		MockHttpServletRequest numeric = new MockHttpServletRequest();
		numeric.addHeader("X-Tenant-Id", "7");
		run(numeric);
		assertThat(requestContext.getTenantId()).isEqualTo(7L);

		MockHttpServletRequest garbage = new MockHttpServletRequest();
		garbage.addHeader("X-Tenant-Id", "acme");
		run(garbage);
		assertThat(requestContext.getTenantId()).isNull();

		run(new MockHttpServletRequest());
		assertThat(requestContext.getTenantId()).isNull();
	}

	@Test
	void idempotencyKey_trimmed_blankReadsNull() throws Exception {
		MockHttpServletRequest withKey = new MockHttpServletRequest();
		withKey.addHeader("X-Idempotency-Key", "  key-1 ");
		run(withKey);
		assertThat(requestContext.getIdempotencyKey()).isEqualTo("key-1");

		MockHttpServletRequest blank = new MockHttpServletRequest();
		blank.addHeader("X-Idempotency-Key", "   ");
		run(blank);
		assertThat(requestContext.getIdempotencyKey()).isNull();
	}

	@Test
	void forwardedFor_winsOverXForwardedForAndRemoteAddr() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("Forwarded", "for=203.0.113.4;host=api.example.com;proto=https");
		request.addHeader("X-Forwarded-For", "10.0.0.9");
		request.setRemoteAddr("10.0.0.9");

		assertThat(resolveIp(request)).isEqualTo("203.0.113.4");
	}

	@Test
	void remoteAddr_isTheFallback() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.setRemoteAddr("198.51.100.7");

		assertThat(resolveIp(request)).isEqualTo("198.51.100.7");
	}

	@Test
	void forwardedFor_stripsIpv4Port_andIpv6Brackets() throws Exception {
		MockHttpServletRequest ipv4 = new MockHttpServletRequest();
		ipv4.addHeader("Forwarded", "for=\"192.0.2.60:8080\";proto=https");
		assertThat(resolveIp(ipv4)).isEqualTo("192.0.2.60");

		MockHttpServletRequest ipv6 = new MockHttpServletRequest();
		ipv6.addHeader("Forwarded", "for=\"[2001:db8:cafe::17]:4711\"");
		assertThat(resolveIp(ipv6)).isEqualTo("2001:db8:cafe::17");
	}

	@Test
	void forwardedFor_firstHopWins_obfuscatedFallsBack() throws Exception {
		MockHttpServletRequest multiHop = new MockHttpServletRequest();
		multiHop.addHeader("Forwarded", "for=203.0.113.4, for=10.0.0.1");
		assertThat(resolveIp(multiHop)).isEqualTo("203.0.113.4");

		MockHttpServletRequest hidden = new MockHttpServletRequest();
		hidden.addHeader("Forwarded", "for=_hidden;proto=https");
		hidden.setRemoteAddr("198.51.100.7");
		assertThat(resolveIp(hidden)).isEqualTo("198.51.100.7");
	}

	@Test
	void contextHeaders_capturedCaseInsensitively_andMirroredIntoMdcDuringRequest() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("X-User-Id", "42");
		request.addHeader("x-tenant-id", "7");
		request.addHeader("x-platform", "ios");
		request.addHeader("x-device-id", "device-1");
		request.addHeader("x-country-code", "US");
		request.addHeader("x-city", "San Francisco");
		request.addHeader("x-app-version", " ");
		Map<String, String> mdcDuringRequest = new HashMap<>();
		FilterChain capturing = (req, res) -> mdcDuringRequest.putAll(MDC.getCopyOfContextMap());

		interceptor.doFilter(request, new MockHttpServletResponse(), capturing);

		assertThat(requestContext.getPlatform()).isEqualTo("ios");
		assertThat(requestContext.getDeviceId()).isEqualTo("device-1");
		assertThat(requestContext.getCountryCode()).isEqualTo("US");
		assertThat(requestContext.getCity()).isEqualTo("San Francisco");
		assertThat(requestContext.getAppVersion()).isNull();
		assertThat(requestContext.getRegion()).isNull();
		assertThat(mdcDuringRequest)
				.containsEntry(CustomHeaders.REQUEST_ID_HEADER.getKey(), "minted-id")
				.containsEntry(CustomHeaders.USER_ID_HEADER.getKey(), "42")
				.containsEntry(CustomHeaders.TENANT_ID_HEADER.getKey(), "7")
				.containsEntry(CustomHeaders.PLATFORM_HEADER.getKey(), "ios")
				.containsEntry(CustomHeaders.COUNTRY_CODE_HEADER.getKey(), "US")
				.doesNotContainKey(CustomHeaders.APP_VERSION_HEADER.getKey());
	}

	@Test
	void longHeaderValues_areCappedInMdc_butKeptWholeInRequestContext() throws Exception {
		String huge = "x".repeat(7_000);
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("x-device-id", huge);
		request.addHeader("X-Idempotency-Key", huge);
		request.addHeader("Forwarded", "for=" + huge);
		Map<String, String> mdcDuringRequest = new HashMap<>();
		FilterChain capturing = (req, res) -> mdcDuringRequest.putAll(MDC.getCopyOfContextMap());

		interceptor.doFilter(request, new MockHttpServletResponse(), capturing);

		String capped = "x".repeat(RequestInterceptor.MAX_MDC_VALUE_LENGTH);
		assertThat(mdcDuringRequest)
				.containsEntry(CustomHeaders.DEVICE_ID_HEADER.getKey(), capped)
				.containsEntry(CustomHeaders.IDEMPOTENCY_KEY.getKey(), capped)
				.containsEntry(RequestInterceptor.CLIENT_IP_MDC_KEY, capped);
		assertThat(requestContext.getDeviceId()).isEqualTo(huge);
		assertThat(requestContext.getIdempotencyKey()).isEqualTo(huge);
	}

	@Test
	void mdcIsClearedAfterRequest_evenWhenChainThrows() throws Exception {
		FilterChain failing = (req, res) -> {
			throw new IllegalStateException("boom");
		};
		try {
			interceptor.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), failing);
		} catch (IllegalStateException expected) {
			// the container sees it; MDC must still be clean
		}

		assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
	}

	@ParameterizedTest
	@EnumSource(value = DispatcherType.class, names = { "ASYNC", "ERROR" })
	void redispatch_restoresTheRequestsMdc_withoutMintingANewId(DispatcherType dispatcherType) throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader("X-User-Id", "42");
		MockHttpServletResponse response = new MockHttpServletResponse();
		interceptor.doFilter(request, response, new MockFilterChain());
		redispatchAs(request, dispatcherType);
		Map<String, String> mdcDuringRedispatch = new HashMap<>();

		interceptor.doFilter(request, response, (req, res) -> mdcDuringRedispatch.putAll(MDC.getCopyOfContextMap()));

		assertThat(mdcDuringRedispatch)
				.containsEntry(CustomHeaders.REQUEST_ID_HEADER.getKey(), "minted-id")
				.containsEntry(CustomHeaders.USER_ID_HEADER.getKey(), "42");
		verify(idGenerator, times(1)).generateId();
		assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
	}

	@Test
	void errorDispatch_ofARequestThisFilterNeverSaw_getsItsOwnRequestId() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest();
		redispatchAs(request, DispatcherType.ERROR);
		Map<String, String> mdcDuringDispatch = new HashMap<>();

		interceptor.doFilter(request, new MockHttpServletResponse(),
				(req, res) -> mdcDuringDispatch.putAll(MDC.getCopyOfContextMap()));

		assertThat(mdcDuringDispatch).containsEntry(CustomHeaders.REQUEST_ID_HEADER.getKey(), "minted-id");
		assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
	}

	@Test
	void debugBodyLog_keepsASmallBodyWhole() throws Exception {
		List<String> lines = runWithDebugBodyLog(postWithBody("{\"name\": \"pen\"}"), readWholeBody(new byte[1][]));

		assertThat(lines).containsExactly("Incoming request: POST /items | Body: {\"name\": \"pen\"}");
	}

	@Test
	void debugBodyLog_cutsTheBodyAt2Kb_whileTheControllerStillReadsAllOfIt() throws Exception {
		byte[][] readByController = new byte[1][];

		List<String> lines = runWithDebugBodyLog(postWithBody("x".repeat(60 * 1024)), readWholeBody(readByController));

		assertThat(readByController[0]).hasSize(60 * 1024);
		assertThat(lines).containsExactly("Incoming request: POST /items | Body: "
				+ "x".repeat(RequestInterceptor.MAX_LOGGED_BODY_BYTES) + " ...(cut at 2048 bytes)");
	}

	@Test
	void debugBodyLog_bodyOfExactly2Kb_isNotMarkedCut() throws Exception {
		String body = "y".repeat(RequestInterceptor.MAX_LOGGED_BODY_BYTES);

		List<String> lines = runWithDebugBodyLog(postWithBody(body), readWholeBody(new byte[1][]));

		assertThat(lines).containsExactly("Incoming request: POST /items | Body: " + body);
	}

	private MockHttpServletRequest postWithBody(String body) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/items");
		request.setContent(body.getBytes(StandardCharsets.UTF_8));
		return request;
	}

	/** Reads the body as a controller would, which is what fills the logging cache. */
	private FilterChain readWholeBody(byte[][] into) {
		return (req, res) -> into[0] = req.getInputStream().readAllBytes();
	}

	private List<String> runWithDebugBodyLog(MockHttpServletRequest request, FilterChain chain) throws Exception {
		List<String> lines = new CopyOnWriteArrayList<>();
		String loggerName = RequestInterceptor.class.getName();
		LoggerContext logging = (LoggerContext) LogManager.getContext(false);
		AbstractAppender capture = new AbstractAppender("capture", null, null, true, Property.EMPTY_ARRAY) {
			@Override
			public void append(LogEvent event) {
				lines.add(event.getMessage().getFormattedMessage());
			}
		};
		capture.start();
		LoggerConfig loggerConfig = new LoggerConfig(loggerName, Level.DEBUG, false);
		loggerConfig.addAppender(capture, Level.DEBUG, null);
		logging.getConfiguration().addLogger(loggerName, loggerConfig);
		logging.updateLoggers();
		try {
			interceptor.doFilter(request, new MockHttpServletResponse(), chain);
			Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !lines.isEmpty());
			return lines;
		} finally {
			logging.getConfiguration().removeLogger(loggerName);
			logging.updateLoggers();
			capture.stop();
		}
	}

	/** As the container does: an error dispatch also carries the error request attributes. */
	private void redispatchAs(MockHttpServletRequest request, DispatcherType dispatcherType) {
		request.setDispatcherType(dispatcherType);
		if (dispatcherType == DispatcherType.ERROR) {
			request.setAttribute(WebUtils.ERROR_REQUEST_URI_ATTRIBUTE, "/test/boom");
		}
	}
}
