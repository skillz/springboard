package com.springboard.jpa.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.actuate.endpoint.StatusAggregator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

class ReaderHealthIndicatorTest {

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
	void unknownReader_neverOutranksAHealthyWriter_whenSpringBootAggregates() {
		assertThat(StatusAggregator.getDefault().getAggregateStatus(Status.UP, Status.UNKNOWN)).isEqualTo(Status.UP);
		assertThat(StatusAggregator.getDefault().getAggregateStatus(Status.DOWN, Status.UNKNOWN)).isEqualTo(Status.DOWN);
	}
}
