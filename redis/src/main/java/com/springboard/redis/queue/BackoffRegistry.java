package com.springboard.redis.queue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of named {@link BackoffStrategy}s, seeded with the built-ins
 * ({@code immediate}, {@code fixed}, {@code exponential}). Custom strategies can be registered
 * per queue.
 */
public final class BackoffRegistry {

	private final Map<String, BackoffStrategy> strategies = new ConcurrentHashMap<>();

	public BackoffRegistry() {
		// No backoff configured -> retry immediately.
		strategies.put("immediate", job -> 0L);

		// Constant delay.
		strategies.put("fixed", job -> job.getOptions().getBackoff().getDelay());

		// Doubling delay; mutate-and-persist the stored delay so successive retries grow.
		strategies.put("exponential", job -> {
			JobOptions.Backoff backoff = job.getOptions().getBackoff();
			long delay = backoff.getDelay();
			backoff.setDelay(delay * 2);
			return delay;
		});
	}

	public void register(String name, BackoffStrategy strategy) {
		strategies.put(name, strategy);
	}

	public boolean has(String name) {
		return strategies.containsKey(name);
	}

	public BackoffStrategy get(String name) {
		return strategies.get(name);
	}
}
