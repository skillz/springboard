package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static com.springboard.redis.queue.QueueTestSupport.awaitUntil;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * P5, P6, B2, B4, B6 — producer memory, listener lifetime, and the inspection/ops surface.
 */
@Testcontainers(disabledWithoutDocker = true)
class LifecycleIntegrationTest {

	/**
	 * P5: with {@code storeJobs} off by default, a producer must not accumulate a Job per save.
	 * Eviction is keyed to job completion, so a producer of pending timers would otherwise retain
	 * every one of them.
	 */
	@Test
	void producerDoesNotAccumulateJobsByDefault() {
		Queue<String> queue = Queue.create("it-no-cache",
				String.class, QueueTestSupport.settings().isWorker(false).build());
		try {
			for (int i = 0; i < 200; i++) {
				queue.createJob("p" + i).delayFor(Duration.ofHours(1)).save();
			}

			assertThat(queue.jobs.size()).as("producer retained jobs that nothing will ever evict").isEqualTo(0);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** Opting in still works, and still returns the cached instance. */
	@Test
	void storeJobsCanBeOptedIntoAndServesTheCache() {
		Queue<String> queue = Queue.create("it-cache-optin",
				String.class, QueueTestSupport.settings().isWorker(false).storeJobs(true).build());
		try {
			Job<String> saved = queue.createJob("cached").save();

			assertThat(queue.jobs.size()).isEqualTo(1);
			assertThat(queue.getJob(saved.getId()) == saved).as("cache should serve the same instance").isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/**
	 * B2: on an injected client — the normal Spring wiring — the client outlives the queue, so
	 * {@code close()} must detach the pub/sub listeners or they stay registered forever.
	 */
	@Test
	void closeDetachesPubSubListenersOnAnInjectedClient() {
		Config config = new Config();
		config.useSingleServer().setAddress(QueueTestSupport.address());
		RedissonClient shared = Redisson.create(config);
		try {
			Queue<String> queue = Queue.create("it-listener-leak", String.class,
					QueueSettings.builder()
							.redissonClient(shared)
							.activateDelayedJobs(true)
							.isWorker(false)
							.build());

			long before = shared.getTopic(queue.keys().events(), StringCodec.INSTANCE).countListeners()
					+ shared.getTopic(queue.keys().earlierDelayed(), StringCodec.INSTANCE).countListeners();
			assertThat(before >= 2).isTrue();

			queue.destroy();
			queue.close();

			awaitUntil(Duration.ofSeconds(10), () ->
					shared.getTopic(queue.keys().events(), StringCodec.INSTANCE).countListeners()
							+ shared.getTopic(queue.keys().earlierDelayed(), StringCodec.INSTANCE)
							.countListeners() == 0);
		} finally {
			shared.shutdown();
		}
	}

	/** B4: the succeeded/failed page must contain no duplicates, whatever SSCAN returns. */
	@Test
	void getJobsFromSetReturnsDistinctJobs() {
		Queue<String> queue = Queue.create("it-distinct",
				String.class, QueueTestSupport.settings().isWorker(false).build());
		try {
			for (int i = 0; i < 40; i++) {
				Job<String> job = queue.createJob("s" + i).save();
				queue.client().getSet(queue.keys().succeeded(), StringCodec.INSTANCE).add(job.getId());
			}

			List<Job<String>> page = queue.getJobsFromSet(JobState.SUCCEEDED, 100);

			long distinct = page.stream().map(Job::getId).distinct().count();
			assertThat(distinct).as("page contained duplicate jobs").isEqualTo(page.size());
			assertThat(page.size()).isEqualTo(40);
		} finally {
			queue.destroy();
			queue.close();
		}
	}

	/** B6: a forced stalled-job check is reachable and reports what it reclaimed. */
	@Test
	void checkStalledJobsIsCallableAndReportsReclaimedCount() {
		Queue<String> queue = Queue.create("it-force-stall", String.class,
				QueueTestSupport.settings().isWorker(false)
						.stallInterval(Duration.ofMillis(200)).build());
		try {
			Job<String> job = queue.createJob("orphan").save();
			String id = job.getId();
			queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).remove(id);
			queue.client().getList(queue.keys().active(), StringCodec.INSTANCE).add(id);
			queue.client().getSet(queue.keys().stalling(), StringCodec.INSTANCE).add(id);

			int reclaimed = queue.checkStalledJobs();

			assertThat(reclaimed).as("the orphaned active job should have been reclaimed").isEqualTo(1);
			assertThat(queue.getJob(id)).isNotNull();
			assertThat(queue.client().getList(queue.keys().waiting(), StringCodec.INSTANCE).contains(id)).as("reclaimed job should be back in waiting").isTrue();
		} finally {
			queue.destroy();
			queue.close();
		}
	}
}
