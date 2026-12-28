package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * P9 — producer-side bounds. {@code saveAll} must chunk rather than buffer a whole batch in client
 * memory, and {@code saveJobAsync} must apply backpressure rather than spawn a task per job.
 *
 * <p>The memory bounds themselves are structural (chunk size / permit count) and not directly
 * observable from a test. What is tested here is that the bounding did not break the behaviour it
 * bounds — chunk-boundary correctness and permit release are the real regression risks.
 */
@Testcontainers(disabledWithoutDocker = true)
class ProducerBoundsIntegrationTest {

	/** Every job must be saved exactly once across many chunks, including a partial final chunk. */
	@Test
	void saveAllChunksWithoutLosingOrDuplicatingJobs() {
		Queue<String> queue = Queue.create("it-saveall-chunk", String.class,
				QueueTestSupport.settings().isWorker(false).saveAllChunkSize(7).build());
		try {
			int total = 50; // 7 full chunks of 7 plus a final chunk of 1
			List<Job<String>> batch = new ArrayList<>();
			for (int i = 0; i < total; i++) {
				batch.add(queue.createJob("j" + i));
			}

			Map<Job<String>, Throwable> errors = queue.saveAll(batch);

			assertThat(errors.isEmpty()).isTrue();

			Set<String> ids = new HashSet<>();
			for (Job<String> job : batch) {
				assertThat(job.getId()).as("every job must receive an id").isNotNull();
				assertThat(ids.add(job.getId())).isTrue();
			}
			assertThat(ids.size()).isEqualTo(total);
			assertThat(queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).size()).as("every job must land in waiting exactly once").isEqualTo(total);
			assertThat(queue.checkHealth().waiting()).isEqualTo(total);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** A chunk size larger than the batch must still work (single partial chunk). */
	@Test
	void saveAllHandlesABatchSmallerThanOneChunk() {
		Queue<String> queue = Queue.create("it-saveall-small", String.class,
				QueueTestSupport.settings().isWorker(false).saveAllChunkSize(1000).build());
		try {
			List<Job<String>> batch = List.of(queue.createJob("a"), queue.createJob("b"));

			assertThat(queue.saveAll(batch).isEmpty()).isTrue();

			assertThat(queue.checkHealth().waiting()).isEqualTo(2);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** Delayed and immediate jobs mixed across a chunk boundary must each go to the right structure. */
	@Test
	void saveAllRoutesDelayedAndImmediateJobsAcrossChunkBoundaries() {
		Queue<String> queue = Queue.create("it-saveall-mixed", String.class,
				QueueTestSupport.settings().isWorker(false).saveAllChunkSize(3).build());
		try {
			List<Job<String>> batch = new ArrayList<>();
			for (int i = 0; i < 10; i++) {
				Job<String> job = queue.createJob("m" + i);
				if (i % 2 == 0) {
					job.delayFor(Duration.ofHours(1));
				}
				batch.add(job);
			}

			assertThat(queue.saveAll(batch).isEmpty()).isTrue();

			HealthCheck health = queue.checkHealth();
			assertThat(health.delayed()).as("the five delayed jobs should be in `delayed`").isEqualTo(5);
			assertThat(health.waiting()).as("the five immediate jobs should be in `waiting`").isEqualTo(5);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * With only two permits, far more async saves than permits must all complete — a permit leak
	 * would deadlock here rather than fail an assertion.
	 */
	@Test
	// SEPARATE_THREAD so a permit leak aborts the test instead of hanging the build forever:
	// the producer blocks inside saveAsync() before any future is available to time out on.
	@Timeout(value = 60, unit = java.util.concurrent.TimeUnit.SECONDS,
			threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void asyncSavesReleaseTheirPermitsSoTheProducerNeverDeadlocks() {
		Queue<String> queue = Queue.create("it-async-permits", String.class,
				QueueTestSupport.settings().isWorker(false).maxInFlightAsyncSaves(2).build());
		try {
			int total = 60;
			List<CompletableFuture<Job<String>>> futures = new ArrayList<>();
			for (int i = 0; i < total; i++) {
				futures.add(queue.createJob("a" + i).saveAsync());
			}

			CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
					.orTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
					.join();

			Set<String> ids = new HashSet<>();
			for (CompletableFuture<Job<String>> future : futures) {
				Job<String> job = future.join();
				assertThat(job.getId()).isNotNull();
				assertThat(ids.add(job.getId())).isTrue();
			}
			assertThat(queue.checkHealth().waiting()).isEqualTo(total);
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
