package com.springboard.web.context;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.springboard.context.CustomHeaders;
import com.springboard.exception.MissingIdempotencyKeyException;
import com.springboard.exception.MissingUserIdException;

import lombok.Getter;
import lombok.Setter;

/**
 * Per-request caller context, filled by {@code RequestInterceptor} before any controller runs.
 * Inject it wherever caller identity is needed.
 *
 * <p>Request-scoped, so it is only usable on the request thread. Read what you need before
 * fanning out to other threads; MDC (which does propagate) carries the tracing headers.
 *
 * <p>Every field reads {@code null} when its header was absent, except {@code requestId},
 * which is minted when the caller didn't send one.
 */
@Getter
@Setter
public class RequestContext {

	private Long userId;

	private Long tenantId;

	private String requestId;

	private String idempotencyKey;

	/** The client IP: the RFC 7239 {@code Forwarded: for=} value, else the transport address. */
	private String ipAddress;

	/** The response projection from the request body's {@code "p"} field, if any. */
	private List<String> projections;

	@Getter(lombok.AccessLevel.NONE)
	@Setter(lombok.AccessLevel.NONE)
	private final Map<CustomHeaders, String> deviceContext = new EnumMap<>(CustomHeaders.class);

	@Getter(lombok.AccessLevel.NONE)
	@Setter(lombok.AccessLevel.NONE)
	private final Map<CustomHeaders, String> locationContext = new EnumMap<>(CustomHeaders.class);

	/** The caller's user id; throws {@link MissingUserIdException} (403) when absent. */
	public Long requireUserId() {
		if (userId == null) {
			throw new MissingUserIdException();
		}
		return userId;
	}

	/** The idempotency key; throws {@link MissingIdempotencyKeyException} (400) when absent. */
	public String requireIdempotencyKey() {
		if (idempotencyKey == null) {
			throw new MissingIdempotencyKeyException();
		}
		return idempotencyKey;
	}

	public void putDeviceContext(CustomHeaders header, String value) {
		deviceContext.put(header, value);
	}

	public void putLocationContext(CustomHeaders header, String value) {
		locationContext.put(header, value);
	}

	public String getPlatform() {
		return deviceContext.get(CustomHeaders.PLATFORM_HEADER);
	}

	public String getAppVersion() {
		return deviceContext.get(CustomHeaders.APP_VERSION_HEADER);
	}

	public String getBuildNumber() {
		return deviceContext.get(CustomHeaders.BUILD_NUMBER_HEADER);
	}

	public String getOsVersion() {
		return deviceContext.get(CustomHeaders.OS_VERSION_HEADER);
	}

	public String getDeviceModel() {
		return deviceContext.get(CustomHeaders.DEVICE_MODEL_HEADER);
	}

	public String getDeviceId() {
		return deviceContext.get(CustomHeaders.DEVICE_ID_HEADER);
	}

	public String getCountryCode() {
		return locationContext.get(CustomHeaders.COUNTRY_CODE_HEADER);
	}

	public String getCountry() {
		return locationContext.get(CustomHeaders.COUNTRY_HEADER);
	}

	public String getRegion() {
		return locationContext.get(CustomHeaders.REGION_HEADER);
	}

	public String getCity() {
		return locationContext.get(CustomHeaders.CITY_HEADER);
	}

	public String getLocation() {
		return locationContext.get(CustomHeaders.LOCATION_HEADER);
	}
}
