package com.springboard.kafka;

import java.time.Duration;

import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * How often a record whose listener throws is delivered again before it goes to its dead-letter
 * topic, bound from {@code springboard.kafka.consumer.retry.*}. The defaults deliver a record four
 * times in all, waiting 1 s, 2 s and 4 s in between. Retries run in place, so the partition waits
 * for them and order per key is kept.
 */
@Data
@Validated
@ConfigurationProperties(prefix = "springboard.kafka.consumer.retry")
public class KafkaRetryConfig {

	/** Wait before the first retry. */
	@NotNull
	@DurationMin(millis = 1)
	private Duration initialInterval = Duration.ofSeconds(1);

	/** Each wait is the previous one times this. */
	@DecimalMin("1.0")
	private double multiplier = 2.0;

	/** No wait is longer than this. */
	@NotNull
	@DurationMin(millis = 1)
	private Duration maxInterval = Duration.ofSeconds(8);

	/** Deliveries in all, the first included; 1 sends a failed record straight to its dead-letter topic. */
	@Min(1)
	private int maxAttempts = 4;

	BackOff backOff() {
		ExponentialBackOff backOff = new ExponentialBackOff(initialInterval.toMillis(), multiplier);
		backOff.setMaxInterval(maxInterval.toMillis());
		// ExponentialBackOff counts retries, not deliveries.
		backOff.setMaxAttempts(maxAttempts - 1L);
		return backOff;
	}
}
