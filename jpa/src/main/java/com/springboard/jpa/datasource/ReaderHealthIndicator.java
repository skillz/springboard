package com.springboard.jpa.datasource;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

import lombok.RequiredArgsConstructor;

/**
 * The reader's health, which never takes the application DOWN: a replica outage fails read-only
 * transactions but nothing else, so a load balancer probing {@code /actuator/health} must keep
 * sending traffic. An unreachable reader reports {@code UNKNOWN}, which Spring Boot ranks below
 * {@code UP} when it aggregates, with the probe's error in the details.
 */
@RequiredArgsConstructor
public class ReaderHealthIndicator implements HealthIndicator {

	static final String IMPACT = "read-only transactions fail until the reader is reachable; writes are unaffected";

	private final HealthIndicator delegate;

	@Override
	public Health health() {
		Health health = delegate.health();
		if (Status.UP.equals(health.getStatus())) {
			return health;
		}
		return Health.unknown().withDetails(health.getDetails()).withDetail("impact", IMPACT).build();
	}
}
