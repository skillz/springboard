package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.util.backoff.BackOffExecution;

class KafkaRetryConfigTest {

	@Test
	void defaults_deliverFourTimes_waiting1s2s4s() {
		assertThat(waits(new KafkaRetryConfig())).containsExactly(1_000L, 2_000L, 4_000L);
	}

	@Test
	void waits_stopGrowingAtMaxInterval() {
		KafkaRetryConfig config = new KafkaRetryConfig();
		config.setMaxAttempts(6);
		config.setMaxInterval(Duration.ofSeconds(3));

		assertThat(waits(config)).containsExactly(1_000L, 2_000L, 3_000L, 3_000L, 3_000L);
	}

	@Test
	void oneAttempt_meansNoRetry() {
		KafkaRetryConfig config = new KafkaRetryConfig();
		config.setMaxAttempts(1);

		assertThat(waits(config)).isEmpty();
	}

	@Test
	void multiplierOne_waitsTheSameEachTime() {
		KafkaRetryConfig config = new KafkaRetryConfig();
		config.setInitialInterval(Duration.ofMillis(100));
		config.setMultiplier(1.0);

		assertThat(waits(config)).containsExactly(100L, 100L, 100L);
	}

	private List<Long> waits(KafkaRetryConfig config) {
		BackOffExecution execution = config.backOff().start();
		List<Long> waits = new ArrayList<>();
		for (long wait = execution.nextBackOff(); wait != BackOffExecution.STOP && waits.size() < 20;
				wait = execution.nextBackOff()) {
			waits.add(wait);
		}
		return waits;
	}
}
