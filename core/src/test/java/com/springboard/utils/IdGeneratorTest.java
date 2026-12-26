package com.springboard.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.github.f4b6a3.ulid.Ulid;

class IdGeneratorTest {

	private final IdGenerator idGenerator = new IdGenerator();

	@Test
	void generateId_isA26CharCrockfordUlid() {
		String id = idGenerator.generateId();

		assertThat(id).hasSize(26).matches("[0-9A-HJKMNP-TV-Z]{26}");
		assertThat(Ulid.isValid(id)).isTrue();
	}

	@Test
	void generateId_encodesTheCurrentMillisecond() {
		long before = System.currentTimeMillis();
		String id = idGenerator.generateId();
		long after = System.currentTimeMillis();

		assertThat(Ulid.from(id).getTime()).isBetween(before, after);
	}

	@Test
	void generateId_sortsByCreationMillisecond() throws Exception {
		String earlier = idGenerator.generateId();
		Thread.sleep(2);
		String later = idGenerator.generateId();

		assertThat(later).isGreaterThan(earlier);
	}

	@Test
	void generateId_isUniqueAcrossConcurrentVirtualThreads() throws Exception {
		int threads = 64;
		int idsPerThread = 5_000;
		Set<String> ids = ConcurrentHashMap.newKeySet();
		CountDownLatch start = new CountDownLatch(1);

		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<?>> futures = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				futures.add(executor.submit(() -> {
					start.await();
					for (int i = 0; i < idsPerThread; i++) {
						ids.add(idGenerator.generateId());
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> future : futures) {
				future.get();
			}
		}

		assertThat(ids).hasSize(threads * idsPerThread);
	}
}
