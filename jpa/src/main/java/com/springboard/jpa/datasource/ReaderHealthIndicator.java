package com.springboard.jpa.datasource;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

import com.springboard.utils.Promise;

/**
 * The reader's health, which never takes the application DOWN and never holds up
 * {@code /actuator/health}: a replica outage fails read-only transactions but nothing else, so a
 * load balancer probing the endpoint must keep sending traffic and get its answer in time.
 *
 * <p>An unreachable reader reports {@code UNKNOWN}, which Spring Boot ranks below {@code UP} when it
 * aggregates, with the probe's error in the details. The probe waits for a pool connection, so a
 * reader that is down, hung or saturated would make it as slow as the pool's
 * {@code connection-timeout}; it runs on its own virtual thread and a caller waits at most
 * {@link #PROBE_TIMEOUT} for it, then reports {@code UNKNOWN}. One probe runs at a time: callers
 * arriving while it runs share its result instead of starting another.
 */
public class ReaderHealthIndicator implements HealthIndicator {

	static final String IMPACT = "read-only transactions fail until the reader is reachable; writes are unaffected";
	static final Duration PROBE_TIMEOUT = Duration.ofSeconds(1);

	private final HealthIndicator delegate;
	private final Duration probeTimeout;
	private final AtomicReference<CompletableFuture<Health>> inFlight = new AtomicReference<>();

	public ReaderHealthIndicator(HealthIndicator delegate) {
		this(delegate, PROBE_TIMEOUT);
	}

	ReaderHealthIndicator(HealthIndicator delegate, Duration probeTimeout) {
		this.delegate = delegate;
		this.probeTimeout = probeTimeout;
	}

	@Override
	public Health health() {
		try {
			return asReaderHealth(probe().get(probeTimeout.toMillis(), TimeUnit.MILLISECONDS));
		}
		catch (TimeoutException e) {
			return unknown(Health.unknown().withDetail("error", "probe took longer than " + probeTimeout.toMillis() + " ms"));
		}
		catch (ExecutionException e) {
			return unknown(Health.unknown().withException(e.getCause()));
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return unknown(Health.unknown().withException(e));
		}
	}

	private CompletableFuture<Health> probe() {
		CompletableFuture<Health> started = new CompletableFuture<>();
		CompletableFuture<Health> running = inFlight.compareAndExchange(null, started);
		if (running != null) {
			return running;
		}
		Promise.runAsync("reader-health-probe", () -> {
			try {
				started.complete(delegate.health());
			}
			catch (RuntimeException | Error e) {
				started.completeExceptionally(e);
			}
			finally {
				inFlight.compareAndSet(started, null);
			}
		});
		return started;
	}

	private Health asReaderHealth(Health health) {
		if (Status.UP.equals(health.getStatus())) {
			return health;
		}
		return unknown(Health.unknown().withDetails(health.getDetails()));
	}

	private Health unknown(Health.Builder builder) {
		return builder.withDetail("impact", IMPACT).build();
	}
}
