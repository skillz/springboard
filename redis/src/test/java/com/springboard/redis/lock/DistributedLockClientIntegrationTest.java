package com.springboard.redis.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.TestRedis;

/** {@link DistributedLockClient} against Redis in Docker ({@link TestRedis}). */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DistributedLockClientIntegrationTest {

	private RedissonClient redissonClient;
	private DistributedLockClient locks;

	@BeforeAll
	void connect() {
		redissonClient = TestRedis.newClient("lock-test");
		locks = new DistributedLockClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		redissonClient.shutdown();
	}

	/** Runs {@code action} on its own virtual thread and waits for it, so it competes as another holder. */
	private <T> T onAnotherThread(java.util.concurrent.Callable<T> action) throws Exception {
		CompletableFuture<T> result = new CompletableFuture<>();
		Thread.ofVirtual().start(() -> {
			try {
				result.complete(action.call());
			} catch (Throwable failure) {
				result.completeExceptionally(failure);
			}
		});
		return result.get(10, TimeUnit.SECONDS);
	}

	@Test
	void heldLock_isRefusedToAnotherThread_with409_untilReleased() throws Exception {
		String key = "Lock:it:held";
		locks.lock(key, 1, TimeUnit.SECONDS);
		try {
			Throwable refused = onAnotherThread(() -> {
				try {
					locks.lock(key, 100, TimeUnit.MILLISECONDS);
					return null;
				} catch (LockAcquireException e) {
					return e;
				}
			});
			assertThat(refused).isInstanceOf(LockAcquireException.class)
					.hasMessageContaining(key)
					.extracting(e -> ((LockAcquireException) e).getHttpStatus()).isEqualTo(409);
		} finally {
			locks.unlock(key);
		}

		Boolean takenAfterRelease = onAnotherThread(() -> {
			locks.lock(key, 1, TimeUnit.SECONDS);
			locks.unlock(key);
			return true;
		});
		assertThat(takenAfterRelease).isTrue();
	}

	@Test
	void unlockByANonOwner_isANoOp() throws Exception {
		String key = "Lock:it:non-owner";
		locks.lock(key, 1, TimeUnit.SECONDS);
		try {
			onAnotherThread(() -> {
				locks.unlock(key);
				return null;
			});

			assertThat(redissonClient.getLock(key).isLocked()).isTrue();
		} finally {
			locks.unlock(key);
		}
		assertThat(redissonClient.getLock(key).isLocked()).isFalse();
	}

	@Test
	void runWithLock_releasesWhenTheActionThrows() {
		String key = "Lock:it:throws";

		assertThatThrownBy(() -> locks.runWithLock(key, 1, TimeUnit.SECONDS, () -> {
			throw new IllegalStateException("boom");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(redissonClient.getLock(key).isLocked()).isFalse();
	}

	@Test
	void anActionThatLeavesTheThreadInterrupted_stillReleasesTheLock() throws Exception {
		String key = "Lock:it:interrupted-action";

		Boolean flagKept = onAnotherThread(() -> {
			locks.runWithLock(key, 1, TimeUnit.SECONDS, () -> Thread.currentThread().interrupt());
			return Thread.interrupted();
		});

		assertThat(flagKept).as("the caller's interrupt flag survives the unlock").isTrue();
		assertThat(redissonClient.getLock(key).isLocked()).as("released, not left to the watchdog").isFalse();
	}

	@Test
	void callWithLock_returnsTheResult_andReleases() {
		String key = "Lock:it:call";

		String result = locks.callWithLock(key, 1, TimeUnit.SECONDS,
				() -> redissonClient.getLock(key).isHeldByCurrentThread() ? "held" : "not held");

		assertThat(result).isEqualTo("held");
		assertThat(redissonClient.getLock(key).isLocked()).isFalse();
	}

	@Test
	void explicitLease_releasesOnItsOwn() {
		String key = "Lock:it:lease";

		locks.lock(key, 1, 300, TimeUnit.MILLISECONDS);

		assertThat(redissonClient.getLock(key).isLocked()).isTrue();
		Awaitility.await().atMost(Duration.ofSeconds(3))
				.untilAsserted(() -> assertThat(redissonClient.getLock(key).isLocked()).isFalse());
	}

	@Test
	void explicitLease_onAHeldLock_isRefused_andAnInterruptedWaitThrows() throws Exception {
		String key = "Lock:it:lease-held";
		locks.lock(key, 1, TimeUnit.SECONDS);
		try {
			Throwable refused = onAnotherThread(() -> {
				try {
					locks.lock(key, 100, 1_000, TimeUnit.MILLISECONDS);
					return null;
				} catch (LockAcquireException e) {
					return e;
				}
			});
			assertThat(refused).isInstanceOf(LockAcquireException.class).hasMessageContaining("not acquired");

			Boolean flagKept = onAnotherThread(() -> {
				Thread.currentThread().interrupt();
				try {
					locks.lock(key, 5_000, 1_000, TimeUnit.MILLISECONDS);
					return false;
				} catch (LockAcquireException e) {
					return e.getMessage().contains("interrupted") && Thread.currentThread().isInterrupted();
				}
			});
			assertThat(flagKept).isTrue();
		} finally {
			locks.unlock(key);
		}
	}

	@Test
	void alreadyInterruptedThread_isRefused_andNeverTakesTheLock() throws Exception {
		String key = "Lock:it:pre-interrupted";

		Boolean refusedWithFlag = onAnotherThread(() -> {
			Thread.currentThread().interrupt();
			try {
				locks.lock(key, 1, TimeUnit.SECONDS);
				return false;
			} catch (LockAcquireException e) {
				return e.getMessage().contains("interrupted") && Thread.currentThread().isInterrupted();
			}
		});

		assertThat(refusedWithFlag).isTrue();
		assertThat(redissonClient.getLock(key).isLocked()).as("nothing left in Redis").isFalse();
	}

	@Test
	void callWithLock_releasesWhenTheActionThrowsAnError() {
		String key = "Lock:it:error";

		assertThatThrownBy(() -> locks.callWithLock(key, 1, TimeUnit.SECONDS, () -> {
			throw new AssertionError("boom");
		})).isInstanceOf(AssertionError.class).hasNoSuppressedExceptions();

		assertThat(redissonClient.getLock(key).isLocked()).isFalse();
	}

	@Test
	void interruptedWait_throws_andKeepsTheInterruptFlag() throws Exception {
		String key = "Lock:it:interrupted";
		locks.lock(key, 1, TimeUnit.SECONDS);
		try {
			CountDownLatch waiting = new CountDownLatch(1);
			AtomicReference<Throwable> thrown = new AtomicReference<>();
			AtomicBoolean flagKept = new AtomicBoolean();
			Thread waiter = Thread.ofVirtual().start(() -> {
				waiting.countDown();
				try {
					locks.lock(key, 10, TimeUnit.SECONDS);
				} catch (LockAcquireException e) {
					thrown.set(e);
					flagKept.set(Thread.currentThread().isInterrupted());
				}
			});
			waiting.await();
			Thread.sleep(100);
			waiter.interrupt();
			waiter.join(5_000);

			assertThat(thrown.get()).isInstanceOf(LockAcquireException.class).hasMessageContaining("interrupted");
			assertThat(flagKept).isTrue();
		} finally {
			locks.unlock(key);
		}
	}

	@Test
	void moreWaitersThanRedissonsDefaultSubscriptions_allAcquireOnceTheLocksFree() throws Exception {
		int keys = 300;
		CountDownLatch held = new CountDownLatch(keys);
		CountDownLatch release = new CountDownLatch(1);
		List<Thread> holders = new ArrayList<>();
		for (int i = 0; i < keys; i++) {
			String key = "Lock:it:many:" + i;
			holders.add(Thread.ofVirtual().start(() -> {
				locks.lock(key, 5, TimeUnit.SECONDS);
				held.countDown();
				try {
					release.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					locks.unlock(key);
				}
			}));
		}
		assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();

		java.util.concurrent.atomic.AtomicInteger acquired = new java.util.concurrent.atomic.AtomicInteger();
		List<Thread> waiters = new ArrayList<>();
		for (int i = 0; i < keys; i++) {
			String key = "Lock:it:many:" + i;
			waiters.add(Thread.ofVirtual().start(() -> {
				locks.runWithLock(key, 10, TimeUnit.SECONDS, acquired::incrementAndGet);
			}));
		}
		Thread.sleep(1_000);
		release.countDown();
		for (Thread thread : holders) {
			thread.join(30_000);
		}
		for (Thread thread : waiters) {
			thread.join(30_000);
		}

		assertThat(acquired).hasValue(keys);
	}

	@Test
	void callWithLock_serialisesConcurrentWriters() throws Exception {
		String key = "Lock:it:counter";
		int[] unguarded = { 0 };
		List<Thread> writers = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			writers.add(Thread.ofVirtual().start(() -> {
				for (int j = 0; j < 5; j++) {
					locks.runWithLock(key, 10, TimeUnit.SECONDS, () -> {
						int read = unguarded[0];
						Thread.onSpinWait();
						unguarded[0] = read + 1;
					});
				}
			}));
		}
		for (Thread writer : writers) {
			writer.join(30_000);
		}

		assertThat(unguarded[0]).isEqualTo(100);
	}
}
