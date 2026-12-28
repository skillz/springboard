package com.springboard.redis.queue;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Drives stalled-job recovery. Runs the {@code checkStalledJobs} script on a fixed interval (the
 * mutex lives inside the script, so many instances coordinate), and keeps every job this instance
 * is processing out of the {@code stalling} set.
 *
 * <p>The heartbeat is <b>one batched task per queue</b>, not one task per job. A task per job on a
 * shared scheduler starves under load — the tasks queue behind each other, every job's heartbeat
 * slips past {@code stallInterval}, and {@code checkStalledJobs} then re-queues jobs that are still
 * running, executing them twice. One task clearing all in-flight ids in a single round trip is
 * both O(1) in scheduled tasks and O(1) in Redis calls.
 *
 * <p>Both tasks run at half {@code stallInterval}: the check because the script's
 * {@code stallBlock} mutex has a full {@code stallInterval} TTL, so polling on the TTL itself makes
 * detection latency drift between 1x and 2x; the heartbeat so that every id is cleared well inside
 * the window that would reclaim it.
 */
final class StalledJobMonitor {

	private final ScheduledExecutorService scheduler;
	private final long intervalMillis;
	private final Runnable checkTask;
	private final Consumer<Set<String>> clearStalling;
	private final Consumer<Throwable> errorSink;

	/** Ids of the jobs this instance is currently processing. */
	private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

	private ScheduledFuture<?> periodic;
	private ScheduledFuture<?> heartbeat;

	public StalledJobMonitor(long intervalMillis, Runnable checkTask,
							 Consumer<Set<String>> clearStalling, Consumer<Throwable> errorSink) {
		this.intervalMillis = intervalMillis;
		this.checkTask = checkTask;
		this.clearStalling = clearStalling;
		this.errorSink = errorSink;
		AtomicInteger seq = new AtomicInteger();
		this.scheduler = Executors.newScheduledThreadPool(2, r -> {
			Thread t = new Thread(r, "tq-stall-" + seq.incrementAndGet());
			t.setDaemon(true);
			return t;
		});
	}

	/** Mark a job as being processed here, so the heartbeat keeps it out of {@code stalling}. */
	public void register(String jobId) {
		inFlight.add(jobId);
	}

	/** Stop heartbeating a job that has finished. */
	public void unregister(String jobId) {
		inFlight.remove(jobId);
	}

	/** Begin the periodic stalled-job check and the liveness heartbeat. */
	public void startPeriodic() {
		long half = heartbeatPeriodMillis();
		periodic = scheduler.scheduleAtFixedRate(this::runCheck, half, half, TimeUnit.MILLISECONDS);
		heartbeat = scheduler.scheduleAtFixedRate(this::runHeartbeat, half, half, TimeUnit.MILLISECONDS);
	}

	/** Half {@code stallInterval}, floored at 1ms. */
	long heartbeatPeriodMillis() {
		return Math.max(1, intervalMillis / 2);
	}

	private void runCheck() {
		try {
			checkTask.run();
		} catch (Throwable t) {
			errorSink.accept(t);
		}
	}

	private void runHeartbeat() {
		if (inFlight.isEmpty()) {
			return;
		}
		try {
			// Snapshot: the set mutates as jobs start and finish, and the consumer performs I/O.
			clearStalling.accept(new HashSet<>(inFlight));
		} catch (Throwable t) {
			errorSink.accept(t);
		}
	}

	/**
	 * Stop looking for other instances' stalled jobs, but keep proving this instance's own jobs are
	 * alive.
	 *
	 * <p>This is the half {@code close()} wants first. The heartbeat is the only thing SREM-ing
	 * in-flight ids out of {@code stalling}, so stopping it before the drain finishes makes every
	 * still-running job look abandoned to the rest of the cluster: another instance reclaims it and
	 * runs it a second time while this one is still legitimately working on it — on an ordinary
	 * successful shutdown, not just a timeout. bee-queue gets this right by attaching the heartbeat
	 * to each job and only halting it once the drain has completed; this split is the same idea.
	 */
	public void stopChecks() {
		if (periodic != null) {
			periodic.cancel(false);
		}
	}

	/**
	 * Stop the liveness heartbeat and release the scheduler. Call this only once in-flight jobs have
	 * finished (or the drain has given up on them) — after this point the cluster is free, and
	 * required, to reclaim anything still in {@code active}.
	 */
	public void stopHeartbeat() {
		if (heartbeat != null) {
			heartbeat.cancel(false);
		}
		scheduler.shutdownNow();
	}

	/** Stop both halves at once. For callers with no drain to wait for. */
	public void stop() {
		stopChecks();
		stopHeartbeat();
	}
}
