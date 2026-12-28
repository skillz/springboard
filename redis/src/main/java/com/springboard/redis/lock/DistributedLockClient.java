package com.springboard.redis.lock;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Distributed locks over Redisson's {@link RLock}, keyed by name: each call resolves the
 * {@link RLock} for its key, so one client serves any number of independent locks.
 *
 * <p>A lock belongs to the thread that took it: the thread that calls {@code lock} must call
 * {@code unlock}. Work handed to {@code Promise.runAsync} or {@code @Async} runs on another thread
 * and can't release it. Prefer {@link #runWithLock} / {@link #callWithLock}, which always release.
 *
 * <p>The overloads without a lease use Redisson's watchdog: the lock is renewed every ~10 s while
 * the JVM lives (30 s lease) and expires about 30 s after the JVM dies. The explicit-lease overload
 * {@link #lock(String, long, long, TimeUnit)} releases after the lease whatever the caller is doing,
 * for batch work that must not hold a lock indefinitely.
 *
 * <p>A thread waiting for a held lock subscribes to that lock's release channel, and those
 * subscriptions come out of the client's subscription budget ({@code subscription-connection-pool-size}
 * x {@code subscriptions-per-connection}, 2,500 with the builder's defaults), shared with
 * {@code RedisPubSubClient} channels and the job queue on the same client. Past the budget, a wait
 * fails early with {@link LockAcquireException} even if the lock frees up within {@code waitTime}.
 */
@Slf4j
@RequiredArgsConstructor
public class DistributedLockClient {

	private final RedissonClient redissonClient;

	/**
	 * Takes the lock with a watchdog-renewed lease, waiting up to {@code waitTime}.
	 *
	 * @throws LockAcquireException if the lock isn't free within {@code waitTime}, or the thread is
	 *     interrupted before or while waiting (the interrupt flag stays set)
	 */
	public void lock(String lockKey, long waitTime, TimeUnit unit) {
		acquire(lockKey, waitTime, unit, (lock, threadId) -> lock.tryLockAsync(waitTime, -1, unit, threadId));
	}

	/**
	 * Takes the lock with an explicit lease and no watchdog: it releases after {@code leaseTime}
	 * whatever the caller is doing.
	 *
	 * @throws LockAcquireException as {@link #lock(String, long, TimeUnit)}
	 */
	public void lock(String lockKey, long waitTime, long leaseTime, TimeUnit unit) {
		acquire(lockKey, waitTime, unit, (lock, threadId) -> lock.tryLockAsync(waitTime, leaseTime, unit, threadId));
	}

	/**
	 * Releases the lock if this thread holds it; otherwise does nothing, so it's safe in a
	 * {@code finally} block after {@link #lock} threw.
	 *
	 * <p>One round trip, and an interrupt can't cut it short: the release is sent asynchronously and
	 * awaited without being interruptible, so an interrupt landing mid-release neither skips it nor
	 * leaves the watchdog renewing a lock nobody holds. Redisson stops the watchdog before sending, so
	 * if the release itself fails (Redis unreachable), the lock expires within the 30 s lease instead
	 * of being renewed for as long as the JVM lives. The thread's interrupt flag is left as it was.
	 *
	 * @throws org.redisson.client.RedisException if Redis doesn't answer the release in time
	 */
	public void unlock(String lockKey) {
		try {
			redissonClient.getLock(lockKey).unlockAsync(Thread.currentThread().threadId()).toCompletableFuture().join();
		} catch (CompletionException e) {
			if (e.getCause() instanceof IllegalMonitorStateException) {
				return;
			}
			throw e.getCause() instanceof RuntimeException cause ? cause : e;
		}
	}

	/** Takes the lock (watchdog lease), runs {@code action} and releases it in {@code finally}. */
	public void runWithLock(String lockKey, long waitTime, TimeUnit unit, Runnable action) {
		callWithLock(lockKey, waitTime, unit, () -> {
			action.run();
			return null;
		});
	}

	/**
	 * Takes the lock (watchdog lease), returns {@code action}'s result and releases it afterwards. If
	 * {@code action} throws, that exception reaches the caller; a failed release is added to it as
	 * suppressed rather than replacing it.
	 *
	 * <p>A release that fails after {@code action} succeeded is logged, not thrown: the action's work
	 * is done, and throwing would tell the caller it failed and invite a retry that does it twice. The
	 * watchdog has already stopped, so the lock expires on its own within its 30 s lease.
	 */
	public <T> T callWithLock(String lockKey, long waitTime, TimeUnit unit, Supplier<T> action) {
		lock(lockKey, waitTime, unit);
		T result;
		try {
			result = action.get();
		} catch (Throwable failure) {
			releaseAfter(failure, lockKey);
			throw failure;
		}
		releaseAfterSuccess(lockKey);
		return result;
	}

	private void releaseAfterSuccess(String lockKey) {
		try {
			unlock(lockKey);
		} catch (RuntimeException releaseFailure) {
			log.warn("lock {} not released after its action succeeded ({}); it expires within its lease",
					lockKey, releaseFailure.getMessage());
		}
	}

	private void releaseAfter(Throwable failure, String lockKey) {
		try {
			unlock(lockKey);
		} catch (RuntimeException releaseFailure) {
			failure.addSuppressed(releaseFailure);
		}
	}

	/**
	 * Sends the attempt and waits for its answer. An interrupt while waiting cancels the attempt
	 * instead of guessing whether it took the lock: Redisson releases a hold that lands after its
	 * answer was cancelled, and that release undoes only this attempt's hold, so a reentrant hold the
	 * thread already had is kept. An answer that was already "acquired" when the interrupt landed is
	 * released here. A thread interrupted before the call never reaches Redis.
	 */
	private void acquire(String lockKey, long waitTime, TimeUnit unit, LockAttempt attempt) {
		if (Thread.currentThread().isInterrupted()) {
			throw interrupted(lockKey, waitTime, unit, new InterruptedException());
		}
		RLock lock = redissonClient.getLock(lockKey);
		CompletableFuture<Boolean> pending = attempt.send(lock, Thread.currentThread().threadId()).toCompletableFuture();
		boolean acquired;
		try {
			acquired = pending.get();
		} catch (InterruptedException e) {
			throw abandon(pending, lockKey, waitTime, unit, e);
		} catch (ExecutionException e) {
			throw e.getCause() instanceof RuntimeException cause ? cause : new CompletionException(e.getCause());
		}
		if (!acquired) {
			throw new LockAcquireException("lock " + lockKey + " not acquired within " + waitTime + " " + unit);
		}
	}

	private LockAcquireException abandon(CompletableFuture<Boolean> pending, String lockKey, long waitTime,
			TimeUnit unit, InterruptedException cause) {
		LockAcquireException interrupted = interrupted(lockKey, waitTime, unit, cause);
		boolean answered = !pending.cancel(false);
		if (answered && !pending.isCompletedExceptionally() && pending.join()) {
			releaseAfter(interrupted, lockKey);
		}
		Thread.currentThread().interrupt();
		return interrupted;
	}

	private LockAcquireException interrupted(String lockKey, long waitTime, TimeUnit unit, Exception cause) {
		return new LockAcquireException(
				"interrupted while acquiring lock " + lockKey + " (wait " + waitTime + " " + unit + ")", cause);
	}

	@FunctionalInterface
	private interface LockAttempt {

		RFuture<Boolean> send(RLock lock, long threadId);
	}
}
