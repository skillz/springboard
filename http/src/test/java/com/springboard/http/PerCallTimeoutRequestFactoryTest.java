package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import reactor.netty.http.client.HttpClient;

class PerCallTimeoutRequestFactoryTest {

	private final PerCallTimeoutRequestFactory factory = new PerCallTimeoutRequestFactory(HttpClient.create(), Duration.ofSeconds(5), "payments");

	@Test
	void sameTimeout_reusesOneFactory() {
		assertThat(factory.factoryFor(Duration.ofMillis(250))).isSameAs(factory.factoryFor(Duration.ofMillis(250)));
		assertThat(factory.factoryFor(Duration.ofMillis(250))).isNotSameAs(factory.factoryFor(Duration.ofMillis(300)));
	}

	@Test
	void pastTheCacheLimit_aTimeoutGetsAFreshFactoryEachCall() {
		for (int i = 1; i <= PerCallTimeoutRequestFactory.MAX_CACHED_TIMEOUTS; i++) {
			factory.factoryFor(Duration.ofMillis(i));
		}
		Duration computed = Duration.ofMillis(PerCallTimeoutRequestFactory.MAX_CACHED_TIMEOUTS + 1);

		assertThat(factory.factoryFor(computed)).isNotNull().isNotSameAs(factory.factoryFor(computed));
		assertThat(factory.factoryFor(Duration.ofMillis(1))).isSameAs(factory.factoryFor(Duration.ofMillis(1)));
	}
}
