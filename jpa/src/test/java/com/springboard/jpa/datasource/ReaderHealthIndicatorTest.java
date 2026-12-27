package com.springboard.jpa.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.springframework.boot.health.actuate.endpoint.StatusAggregator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

import com.springboard.utils.Promise;

class ReaderHealthIndicatorTest {

	private static final Duration SHORT_TIMEOUT = Duration.ofMillis(200);

	@Test
	void healthyReader_isReportedAsIs() {
		Health up = Health.up().withDetail("database", "PostgreSQL").build();

		assertThat(new ReaderHealthIndicator(() -> up).health()).isSameAs(up);
	}

	@Test
	void unreachableReader_isUnknown_withTheProbesErrorAndTheImpact() {
		Health down = Health.down(new IllegalStateException("connection refused")).build();

		Health health = new ReaderHealthIndicator(() -> down).health();

		assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
		assertThat(health.getDetails())
				.containsEntry("error", "java.lang.IllegalStateException: connection refused")
				.containsEntry("impact", ReaderHealthIndicator.IMPACT);
	}

	@Test
	void probeThatThrows_isUnknown_withItsError() {
		HealthIndicator throwing = () -> {
			throw new IllegalStateException("pool closed");
		};

		Health health = new ReaderHealthIndicator(throwing).health();

		assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
		assertThat(health.getDetails())
				.containsEntry("error", "java.lang.IllegalStateException: pool closed")
				.containsEntry("impact", ReaderHealthIndicator.IMPACT);
	}

	@Test
	void hungProbe_isUnknownAfterTheTimeout_notAfterThePoolsConnectionTimeout() throws InterruptedException {
		CountDownLatch release = new CountDownLatch(1);
		ReaderHealthIndicator indicator = new ReaderHealthIndicator(blockingUntil(release, new AtomicInteger()), SHORT_TIMEOUT);
		try {
			long start = System.nanoTime();
			Health health = assertTimeoutPreemptively(Duration.ofSeconds(2), (ThrowingSupplier<Health>) indicator::health);
			Duration took = Duration.ofNanos(System.nanoTime() - start);

			assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
			assertThat(health.getDetails())
					.containsEntry("error", "probe took longer than 200 ms")
					.containsEntry("impact", ReaderHealthIndicator.IMPACT);
			assertThat(took).isBetween(SHORT_TIMEOUT, SHORT_TIMEOUT.plusMillis(500));
		}
		finally {
			release.countDown();
		}
	}

	@Test
	void interruptedCaller_getsUnknown_andKeepsItsInterruptFlag() {
		CountDownLatch release = new CountDownLatch(1);
		ReaderHealthIndicator indicator = new ReaderHealthIndicator(blockingUntil(release, new AtomicInteger()), SHORT_TIMEOUT);
		try {
			Thread.currentThread().interrupt();

			Health health = indicator.health();

			assertThat(Thread.interrupted()).isTrue();
			assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
			assertThat(health.getDetails()).containsEntry("impact", ReaderHealthIndicator.IMPACT);
		}
		finally {
			release.countDown();
		}
	}

	@Test
	void concurrentCallers_shareOneProbe_soAHungReaderCantPileUpProbes() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger probes = new AtomicInteger();
		ReaderHealthIndicator indicator = new ReaderHealthIndicator(blockingUntil(release, probes), SHORT_TIMEOUT);
		try {
			List<?> results = Promise.all(List.of(indicator::health, indicator::health, indicator::health, indicator::health));
			indicator.health();

			assertThat(results).extracting(result -> ((Health) result).getStatus()).containsOnly(Status.UNKNOWN);
			assertThat(probes).hasValue(1);
		}
		finally {
			release.countDown();
		}
	}

	@Test
	void finishedProbe_isNotReused_theNextCallProbesAgain() {
		AtomicInteger probes = new AtomicInteger();
		ReaderHealthIndicator indicator = new ReaderHealthIndicator(() -> {
			probes.incrementAndGet();
			return Health.up().build();
		});

		indicator.health();
		// The in-flight slot is cleared just after the probe completes, so a call right then may still share it.
		Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> indicator.health() != null && probes.get() == 2);

		assertThat(probes).hasValue(2);
	}

	@Test
	void unknownReader_neverOutranksAHealthyWriter_whenSpringBootAggregates() {
		assertThat(StatusAggregator.getDefault().getAggregateStatus(Status.UP, Status.UNKNOWN)).isEqualTo(Status.UP);
		assertThat(StatusAggregator.getDefault().getAggregateStatus(Status.DOWN, Status.UNKNOWN)).isEqualTo(Status.DOWN);
	}

	private HealthIndicator blockingUntil(CountDownLatch release, AtomicInteger probes) {
		return () -> {
			probes.incrementAndGet();
			try {
				release.await();
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return Health.up().build();
		};
	}
}
