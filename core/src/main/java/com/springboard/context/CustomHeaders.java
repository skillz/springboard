package com.springboard.context;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Single source of truth for Skillz's context headers. The wire-header name and the MDC key
 * are the same string, so there is nothing to keep in sync.
 *
 * <p>Inbound, springboard-web reads every entry into {@code RequestContext} and MDC.
 * Outbound, the propagation hooks (HTTP client, Kafka producer, Kafka consumer, scheduler)
 * iterate this enum, so adding an entry here makes a header flow end to end.
 *
 * <p>{@link Group#IDENTITY} entries are parsed into typed fields; {@link Group#DEVICE} and
 * {@link Group#LOCATION} entries are captured verbatim.
 */
@Getter
@RequiredArgsConstructor
public enum CustomHeaders {

	REQUEST_ID_HEADER("X-Req-Id", Group.IDENTITY),
	USER_ID_HEADER("X-User-Id", Group.IDENTITY),
	TENANT_ID_HEADER("X-Tenant-Id", Group.IDENTITY),
	IDEMPOTENCY_KEY("X-Idempotency-Key", Group.IDENTITY),
	PLATFORM_HEADER("X-Platform", Group.DEVICE),
	APP_VERSION_HEADER("X-App-Version", Group.DEVICE),
	BUILD_NUMBER_HEADER("X-Build-Number", Group.DEVICE),
	OS_VERSION_HEADER("X-OS-Version", Group.DEVICE),
	DEVICE_MODEL_HEADER("X-Device-Model", Group.DEVICE),
	DEVICE_ID_HEADER("X-Device-Id", Group.DEVICE),
	COUNTRY_CODE_HEADER("X-Country-Code", Group.LOCATION),
	COUNTRY_HEADER("X-Country", Group.LOCATION),
	REGION_HEADER("X-Region", Group.LOCATION),
	CITY_HEADER("X-City", Group.LOCATION),
	LOCATION_HEADER("X-Location", Group.LOCATION);

	private final String key;
	private final Group group;

	public enum Group {
		/** Identifies the request and the caller; parsed into a typed {@code RequestContext} field. */
		IDENTITY,
		/** Optional device/client header, captured verbatim. */
		DEVICE,
		/** Optional client-location header, captured verbatim. */
		LOCATION
	}
}
