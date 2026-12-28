package com.springboard.redis.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.PausableRedis;

/** {@link DistributedLockClient} releases when Redis stalls or the thread is interrupted mid-release. */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DistributedLockClientStallIntegrationTest {

	private PausableRedis redis;
	private RedissonClient redissonClient;
	private DistributedLockClient locks;

	@BeforeAll
	void connect() {
		redis = new PausableRedis();
		redissonClient = redis.newClient();
		locks = new DistributedLockClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		redissonClient.shutdown();
		redis.stop();
	}

	@Test
	void releaseThatTimesOut_keepsTheActionsException_andTheLockIsNotRenewed() {
		String key = "Lock:stall:release";
		AtomicReference<CompletableFuture<Void>> stall = new AtomicReference<>();

		assertThatThrownBy(() -> locks.runWithLock(key, 1, TimeUnit.SECONDS, () -> {
			stall.set(redis.pauseFor(Duration.ofSeconds(3)));
			throw new IllegalStateException("business failure");
		})).isInstanceOf(IllegalStateException.class)
				.hasMessage("business failure")
				.satisfies(e -> assertThat(e.getSuppressed()).singleElement().isInstanceOf(RedisException.class));

		stall.get().join();
		Awaitility.await().atMost(Duration.ofSeconds(10))
				.untilAsserted(() -> assertThat(redissonClient.getLock(key).isLocked()).isFalse());
	}

	@Test
	void releaseThatTimesOut_afterTheActionSucceeded_returnsTheResult_andTheLockExpires() {
		String key = "Lock:stall:release-after-success";
		AtomicReference<CompletableFuture<Void>> stall = new AtomicReference<>();

		String result = locks.callWithLock(key, 1, TimeUnit.SECONDS, () -> {
			stall.set(redis.pauseFor(Duration.ofSeconds(3)));
			return "debited";
		});

		assertThat(result).isEqualTo("debited");
		stall.get().join();
		Awaitility.await().atMost(Duration.ofSeconds(10))
				.untilAsserted(() -> assertThat(redissonClient.getLock(key).isLocked()).isFalse());
	}

	/**
	 * An interrupt while a nested acquire of a lock the thread already holds is in flight must undo
	 * only that attempt, whether or not its command reached Redis: the outer hold stays.
	 */
	@Test
	void interruptedNestedAcquire_keepsTheOuterHold() throws Exception {
		String key = "Lock:stall:nested";
		AtomicReference<Throwable> innerFailure = new AtomicReference<>();
		AtomicReference<Integer> holdAfter = new AtomicReference<>();
		CompletableFuture<Void> outerHeld = new CompletableFuture<>();
		CompletableFuture<Void> stalled = new CompletableFuture<>();
		CompletableFuture<Void> settled = new CompletableFuture<>();
		Thread holder = Thread.ofVirtual().start(() -> {
			locks.lock(key, 1, TimeUnit.SECONDS);
			try {
				outerHeld.complete(null);
				stalled.join();
				try {
					locks.lock(key, 5, TimeUnit.SECONDS);
				} catch (Throwable e) {
					innerFailure.set(e);
				}
				Thread.interrupted();
				settled.join();
				holdAfter.set(redissonClient.getLock(key).getHoldCount());
			} finally {
				locks.unlock(key);
			}
		});
		outerHeld.get(5, TimeUnit.SECONDS);
		// Shorter than the 1 s command timeout, so the attempt's reply arrives after the interrupt.
		CompletableFuture<Void> stall = redis.pauseFor(Duration.ofMillis(700));
		stalled.complete(null);
		Thread.sleep(200);
		holder.interrupt();
		stall.join();
		Thread.sleep(1000);
		settled.complete(null);
		holder.join(10_000);

		assertThat(innerFailure.get()).isInstanceOf(LockAcquireException.class).hasMessageContaining("interrupted");
		assertThat(holdAfter.get()).as("outer hold kept").isEqualTo(1);
		assertThat(redissonClient.getLock(key).isLocked()).isFalse();
	}

	@Test
	void interruptDuringUnlock_stillReleases_andKeepsTheFlag() throws Exception {
		String key = "Lock:stall:interrupt";
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		AtomicBoolean flagKept = new AtomicBoolean();
		CompletableFuture<Void> locked = new CompletableFuture<>();
		CompletableFuture<Void> release = new CompletableFuture<>();
		Thread holder = Thread.ofVirtual().start(() -> {
			locks.lock(key, 1, TimeUnit.SECONDS);
			locked.complete(null);
			release.join();
			try {
				locks.unlock(key);
			} catch (Throwable e) {
				thrown.set(e);
			}
			flagKept.set(Thread.currentThread().isInterrupted());
		});
		locked.get(5, TimeUnit.SECONDS);

		CompletableFuture<Void> stall = redis.pauseFor(Duration.ofMillis(700));
		release.complete(null);
		Thread.sleep(200);
		holder.interrupt();
		holder.join(10_000);
		stall.join();

		assertThat(thrown.get()).as("unlock threw").isNull();
		assertThat(flagKept).as("interrupt flag kept").isTrue();
		Awaitility.await().atMost(Duration.ofSeconds(5))
				.untilAsserted(() -> assertThat(redissonClient.getLock(key).isLocked()).isFalse());
	}
}
