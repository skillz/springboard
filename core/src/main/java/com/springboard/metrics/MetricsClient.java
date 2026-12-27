package com.springboard.metrics;

import java.time.Duration;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import lombok.RequiredArgsConstructor;

/**
 * Thin facade over Micrometer for custom business metrics; JVM, HTTP, pool and client metrics
 * are instrumented by Spring Boot already.
 *
 * <p>Tags are key/value varargs ({@code k, v, k, v}); an odd count throws. A null value is recorded
 * as {@code none} rather than failing the business call that records it. Tag values must be
 * bounded (channel=sms|email, outcome=ok|fail) — never user ids, request ids or any unbounded
 * string, since Prometheus keeps one series per tag combination.
 */
@RequiredArgsConstructor
public class MetricsClient {

	private final MeterRegistry meterRegistry;

	public void incrementCounter(String name, String... tags) {
		incrementCounter(name, 1L, tags);
	}

	public void incrementCounter(String name, long amount, String... tags) {
		meterRegistry.counter(name, tagsOf(tags)).increment(amount);
	}

	public void recordTimer(String name, Duration duration, String... tags) {
		meterRegistry.timer(name, tagsOf(tags)).record(duration);
	}

	/** Times {@code action} and returns its result; an exception still records the timing. */
	public <T> T timeSupplier(String name, Supplier<T> action, String... tags) {
		return meterRegistry.timer(name, tagsOf(tags)).record(action);
	}

	public void timeRunnable(String name, Runnable action, String... tags) {
		meterRegistry.timer(name, tagsOf(tags)).record(action);
	}

	/** For sizes and counts whose distribution matters but that aren't durations. */
	public void recordDistribution(String name, double value, String... tags) {
		meterRegistry.summary(name, tagsOf(tags)).record(value);
	}

	/**
	 * Registers a gauge read from {@code target} on every scrape. Micrometer holds
	 * {@code target} weakly, so pass a singleton that outlives the gauge.
	 */
	public <T> void registerGauge(String name, T target, ToDoubleFunction<T> valueFn, String... tags) {
		Gauge.builder(name, target, valueFn).tags(tagsOf(tags)).register(meterRegistry);
	}

	static final String NULL_TAG_VALUE = "none";

	private Tags tagsOf(String... tags) {
		if (tags.length % 2 != 0) {
			throw new IllegalArgumentException("tags must be key/value pairs; got odd length=" + tags.length);
		}
		String[] safe = tags;
		for (int i = 1; i < tags.length; i += 2) {
			if (tags[i] == null) {
				if (safe == tags) {
					safe = tags.clone();
				}
				safe[i] = NULL_TAG_VALUE;
			}
		}
		return Tags.of(safe);
	}
}
