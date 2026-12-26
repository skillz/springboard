package com.springboard.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class MetricsClientTest {

	private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
	private final MetricsClient client = new MetricsClient(registry);

	@Test
	void counter_incrementsPerTagCombination() {
		client.incrementCounter("otp.issued", "channel", "sms");
		client.incrementCounter("otp.issued", 4, "channel", "sms");
		client.incrementCounter("otp.issued", "channel", "email");

		assertThat(registry.get("otp.issued").tag("channel", "sms").counter().count()).isEqualTo(5.0);
		assertThat(registry.get("otp.issued").tag("channel", "email").counter().count()).isEqualTo(1.0);
	}

	@Test
	void timers_recordAndPassResultThrough() {
		client.recordTimer("job.duration", Duration.ofMillis(30));
		String result = client.timeSupplier("gateway.latency", () -> "ok", "provider", "a");
		client.timeRunnable("verify.duration", () -> { });

		assertThat(result).isEqualTo("ok");
		assertThat(registry.get("job.duration").timer().count()).isEqualTo(1);
		assertThat(registry.get("gateway.latency").tag("provider", "a").timer().count()).isEqualTo(1);
		assertThat(registry.get("verify.duration").timer().count()).isEqualTo(1);
	}

	@Test
	void distributionAndGauge_areRegistered() {
		AtomicInteger active = new AtomicInteger(3);

		client.recordDistribution("batch.size", 12);
		client.registerGauge("sessions.active", active, AtomicInteger::get, "scope", "global");

		assertThat(registry.get("batch.size").summary().totalAmount()).isEqualTo(12.0);
		assertThat(registry.get("sessions.active").gauge().value()).isEqualTo(3.0);
	}

	@Test
	void nullTagValue_isRecordedAsNone_insteadOfFailingTheCaller() {
		String channel = null;
		String[] tags = { "channel", channel, "outcome", "ok" };

		client.incrementCounter("otp.issued", tags);
		client.recordTimer("otp.latency", Duration.ofMillis(5), tags);

		assertThat(registry.get("otp.issued").tags("channel", "none", "outcome", "ok").counter().count()).isEqualTo(1.0);
		assertThat(registry.get("otp.latency").tag("channel", "none").timer().count()).isEqualTo(1);
		assertThat(tags[1]).as("the caller's array is left as it was").isNull();
	}

	@Test
	void oddTagCount_isRejected() {
		assertThatThrownBy(() -> client.incrementCounter("x", "only-key"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("odd length=1");
	}
}
