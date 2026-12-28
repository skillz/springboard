package com.springboard.redis.messaging.stream;

import com.google.common.base.Preconditions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.redisson.api.stream.StreamMessageId;

/**
 * Polls one stream through a consumer group on a background virtual thread and hands each entry to a
 * handler, acking only after the handler returns. A second thread reclaims entries stranded by
 * consumers that died before acking.
 *
 * <p>Build one per stream via {@link #builder()}, {@link #start()} it after the context is up,
 * {@link #close()} it on shutdown. Delivery is at-least-once — a reclaimed entry may already have
 * been partly processed — so handlers must be idempotent.
 *
 * <p>A handler that throws leaves the entry unacked, so the reclaim loop retries it once it has been
 * idle for {@code reclaimIdle}, rather than losing it. An entry whose handler can never succeed is
 * retried indefinitely; log and return instead of throwing for failures that will not resolve. Each
 * reclaim sweeps the whole pending list, so such entries don't hold up the others.
 *
 * <p>The entries of a batch that were handled are acked together after the batch, in one command.
 *
 * <p>Both loops recreate the consumer group if it disappears, since deleting a stream takes its
 * groups with it. The group is recreated at the start of the new stream, so entries written there
 * before the group came back are still delivered.
 */
@Slf4j
public final class RedisStreamConsumer implements AutoCloseable {

	private static final String GROUP_MISSING_ERROR = "NOGROUP";

	private final RedisStreamClient streamClient;
	private final String stream;
	private final String group;
	private final String consumer;
	private final int batchSize;
	private final Duration blockTimeout;
	private final Duration errorBackoff;
	private final Duration reclaimIdle;
	private final Duration reclaimInterval;
	private final Duration closeTimeout;
	private final Consumer<Map<String, String>> handler;
	/**
	 * Owned rather than {@code Promise.runAsync}: {@link #close()} must drain both loops and wait for
	 * them, which needs an executor it can shut down and await.
	 */
	private final ExecutorService executor;

	/** Released by {@link #close()} so the loops' sleeps return early without an interrupt. */
	private final CountDownLatch stopped = new CountDownLatch(1);

	private volatile boolean running;

	/** Separate from {@code running}: a consumer that was never started is not closed. */
	private volatile boolean closed;

	private RedisStreamConsumer(Builder builder) {
		Preconditions.checkArgument(builder.streamClient != null, "streamClient is required");
		Preconditions.checkArgument(StringUtils.isNotBlank(builder.stream), "stream is required");
		Preconditions.checkArgument(StringUtils.isNotBlank(builder.group), "group is required");
		Preconditions.checkArgument(StringUtils.isNotBlank(builder.consumer), "consumer is required");
		Preconditions.checkArgument(builder.handler != null, "handler is required");
		Preconditions.checkArgument(builder.batchSize > 0,
				"batchSize must be positive, got %s", builder.batchSize);
		requirePositive(builder.blockTimeout, "blockTimeout");
		requirePositive(builder.errorBackoff, "errorBackoff");
		requirePositive(builder.reclaimIdle, "reclaimIdle");
		requirePositive(builder.reclaimInterval, "reclaimInterval");
		requirePositive(builder.closeTimeout, "closeTimeout");
		this.streamClient = builder.streamClient;
		this.stream = builder.stream;
		this.group = builder.group;
		this.consumer = builder.consumer;
		this.batchSize = builder.batchSize;
		this.blockTimeout = builder.blockTimeout;
		this.errorBackoff = builder.errorBackoff;
		this.reclaimIdle = builder.reclaimIdle;
		this.reclaimInterval = builder.reclaimInterval;
		this.closeTimeout = builder.closeTimeout;
		this.handler = builder.handler;
		this.executor = Executors.newThreadPerTaskExecutor(
				Thread.ofVirtual().name("redis-stream-" + builder.stream + "-", 0).factory());
	}

	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Rejects zero as well as null and negative: {@code BLOCK 0} means "block forever" and
	 * {@code Thread.sleep(0)} is a spin, so either would turn a loop into a hot one.
	 */
	private void requirePositive(Duration value, String name) {
		if (value == null || value.isZero() || value.isNegative()) {
			throw new IllegalArgumentException(name + " must be a positive Duration, was " + value);
		}
	}

	/** Creates the consumer group if needed and starts the poll and reclaim loops. */
	public boolean start() {
		if (closed || running) {
			log.warn("ignoring start of closed or already running consumer for stream {}; build a new one to resume; closedFlag={}, runningFlag={}", stream, closed, running);
			return false;
		}
		streamClient.createGroup(stream, group);
		running = true;
		executor.execute(this::poll);
		executor.execute(this::reclaim);
		log.info("stream consumer started: stream={} group={} consumer={}", stream, group, consumer);
		return running;
	}

	/**
	 * Periodically takes over entries stranded by a consumer that died before acking, so they get
	 * handled instead of sitting pending forever.
	 */
	private void reclaim() {
		while (running) {
			try {
				sleep(reclaimInterval);
				if (!running) {
					return;
				}
				sweepPending();
			} catch (Throwable e) {
				if (isGroupMissing(e)) {
					log.warn("consumer group {} missing on stream {}, recreating", group, stream);
					recreateGroup();
					continue;
				}
				if (!running) {
					return;
				}
				log.error("reclaim failed on stream {}", stream, e);
				sleep(errorBackoff);
			}
		}
	}

	/**
	 * Walks the whole pending list once, a page at a time, handling every entry idle long enough.
	 * Pages are {@code batchSize}, like reads: claiming resets every claimed entry's idle time at
	 * once, so a page has to be handled well within {@code reclaimIdle} or another pod's sweep takes
	 * its tail and runs it concurrently; and {@link #close()} budgets for a batch of that size.
	 */
	private void sweepPending() {
		StreamMessageId from = RedisStreamClient.PENDING_START;
		while (running && !Thread.currentThread().isInterrupted()) {
			ClaimedEntries claimed = streamClient.autoClaim(stream, group, consumer, reclaimIdle, from, batchSize);
			if (!claimed.entries().isEmpty()) {
				log.warn("reclaimed {} stranded entries on stream {}", claimed.entries().size(), stream);
				handleBatch(claimed.entries());
			}
			if (claimed.isLast()) {
				return;
			}
			from = claimed.nextId();
		}
	}

	private void poll() {
		while (running) {
			try {
				Map<StreamMessageId, Map<String, String>> entries =
						streamClient.readGroup(stream, group, consumer, batchSize, blockTimeout);
				handleBatch(entries);
			} catch (Throwable e) {
				if (isGroupMissing(e)) {
					log.warn("consumer group {} missing on stream {}, recreating", group, stream);
					recreateGroup();
					continue;
				}
				if (!running) {
					return;
				}
				log.error("read failed on stream {}", stream, e);
				sleep(errorBackoff);
			}
		}
	}

	/**
	 * Handles a batch in order, then acks the entries that were handled in one command. Stops before
	 * the next entry once {@link #close()} has begun, so shutdown waits for one handler rather than
	 * the rest of the batch. Stops at the first interrupt too: after {@link #close()} has fallen back
	 * to interrupting, every remaining handler would short-circuit on the set flag and return as if it
	 * had succeeded, and acking those would lose the entries. Entries left are still pending and get
	 * reclaimed; the ones handled before are acked.
	 */
	private void handleBatch(Map<StreamMessageId, Map<String, String>> entries) {
		List<StreamMessageId> handled = new ArrayList<>(entries.size());
		try {
			for (Map.Entry<StreamMessageId, Map<String, String>> entry : entries.entrySet()) {
				if (!running || Thread.currentThread().isInterrupted()) {
					log.warn("stopping with {} of {} entries unhandled on stream {}; leaving them pending for reclaim",
							entries.size() - handled.size(), entries.size(), stream);
					return;
				}
				if (handleEntry(entry.getKey(), entry.getValue())) {
					handled.add(entry.getKey());
				}
			}
		} finally {
			ack(handled);
		}
	}

	/** Runs the handler; {@code true} if the entry may be acked. */
	private boolean handleEntry(StreamMessageId id, Map<String, String> fields) {
		try {
			handler.accept(fields);
		} catch (Throwable e) {
			// Left unacked deliberately: it stays pending and gets reclaimed, so a transient failure
			// retries instead of dropping the entry.
			log.error("handler failed for entry {} on stream {}, leaving unacked", id, stream, e);
			return false;
		}
		if (Thread.currentThread().isInterrupted()) {
			// The handler returned, but under an interrupt that proves nothing: a caught
			// InterruptedException with the flag restored looks exactly like success. Don't ack; a
			// repeat is recoverable, a lost entry is not.
			log.warn("handler for entry {} on stream {} returned under interrupt, leaving unacked", id, stream);
			return false;
		}
		return true;
	}

	/**
	 * Acks with the interrupt flag cleared, so the entries handled before an interrupt still get their
	 * ack: Redisson refuses a command on an interrupted thread.
	 */
	private void ack(List<StreamMessageId> ids) {
		if (ids.isEmpty()) {
			return;
		}
		boolean interrupted = Thread.interrupted();
		try {
			streamClient.ack(stream, group, ids.toArray(StreamMessageId[]::new));
		} catch (Throwable e) {
			// The work is done but the ack didn't land, so the entries will be redelivered, which is
			// why handlers have to be idempotent.
			log.error("ack failed for {} entries on stream {}", ids.size(), stream, e);
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * Whether a failure is Redis reporting the consumer group gone, anywhere in the cause chain —
	 * Redisson surfaces it wrapped often enough that checking only the top message misses it.
	 */
	private boolean isGroupMissing(Throwable error) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (StringUtils.contains(cause.getMessage(), GROUP_MISSING_ERROR)) {
				return true;
			}
			if (cause.getCause() == cause) {
				return false;
			}
		}
		return false;
	}

	/** Puts the group back after it vanished, at the start of the stream, backing off when even that fails. */
	private void recreateGroup() {
		try {
			streamClient.createGroupFromStart(stream, group);
		} catch (RuntimeException e) {
			log.error("failed to recreate consumer group {} on stream {}: {}", group, stream, e.getMessage());
			sleep(errorBackoff);
		}
	}

	/**
	 * Waits, returning early once {@link #close()} is called. A plain sleep could only be cut short by
	 * an interrupt, which shutdown deliberately avoids — so a stop would otherwise have to wait out a
	 * whole reclaim interval.
	 */
	private void sleep(Duration duration) {
		try {
			stopped.await(duration.toMillis(), TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			running = false;
		}
	}

	/**
	 * Stops both loops and waits for in-flight work to finish. Idempotent, and permanent — a closed
	 * consumer cannot be started again.
	 *
	 * <p>Drains rather than interrupting. An interrupt lands on whatever the threads are doing, which
	 * during a rolling restart is often a handler mid-write or an ack in flight. The loops exit at
	 * their next check, so the wait is bounded by {@code blockTimeout} — a thread still parked in
	 * {@code readGroup} — plus {@code closeTimeout} for the batch it may then be handling. Interrupting
	 * is the last resort if they overrun that, and once interrupted nothing further is acked: the
	 * entries still in the batch stay pending and another consumer reclaims them.
	 */
	@Override
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		if (!running) {
			return;
		}
		running = false;
		// Wakes both sleeps so the drain below isn't waiting out a whole reclaim interval.
		stopped.countDown();
		executor.shutdown();
		Duration budget = blockTimeout.plus(closeTimeout);
		try {
			if (!executor.awaitTermination(budget.toMillis(), TimeUnit.MILLISECONDS)) {
				log.warn("stream consumer did not stop within {} (blockTimeout + closeTimeout) on stream {}; interrupting — entries not fully handled stay pending for reclaim",
						budget, stream);
				executor.shutdownNow();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			executor.shutdownNow();
		}
		log.info("stream consumer stopped: stream={} group={}", stream, group);
	}

	public static class Builder {

		private RedisStreamClient streamClient;
		private String stream;
		private String group;
		private String consumer;
		private Consumer<Map<String, String>> handler;

		private int batchSize = 10;
		private Duration blockTimeout = Duration.ofSeconds(1);
		private Duration errorBackoff = Duration.ofSeconds(5);
		private Duration reclaimIdle = Duration.ofSeconds(60);
		private Duration reclaimInterval = Duration.ofSeconds(30);
		private Duration closeTimeout = Duration.ofSeconds(5);

		public Builder streamClient(RedisStreamClient streamClient) {
			this.streamClient = streamClient;
			return this;
		}

		public Builder stream(String stream) {
			this.stream = stream;
			return this;
		}

		public Builder group(String group) {
			this.group = group;
			return this;
		}

		/**
		 * This pod's name within the group. Must be unique per pod — Redis tracks pending entries per
		 * consumer, so a shared name makes a dead pod's work indistinguishable from a live one's.
		 */
		public Builder consumer(String consumer) {
			this.consumer = consumer;
			return this;
		}

		public Builder handler(Consumer<Map<String, String>> handler) {
			this.handler = handler;
			return this;
		}

		/**
		 * Max entries per read, and per {@code XAUTOCLAIM} page when reclaiming. Defaults to 10. Keep
		 * {@code batchSize} x the slowest handler well under {@code reclaimIdle}.
		 */
		public Builder batchSize(int batchSize) {
			this.batchSize = batchSize;
			return this;
		}

		/**
		 * How long a read waits when the stream is empty. Defaults to 1s. {@link #close()} waits out
		 * a read in progress, and Spring closes consumers one after another, so shutdown takes about
		 * this long per consumer.
		 */
		public Builder blockTimeout(Duration blockTimeout) {
			this.blockTimeout = blockTimeout;
			return this;
		}

		/** Pause after a failed Redis read, so an outage doesn't turn into a hot retry loop. Defaults to 5s. */
		public Builder errorBackoff(Duration errorBackoff) {
			this.errorBackoff = errorBackoff;
			return this;
		}

		/**
		 * How long an entry must sit unacked before another consumer may take it over. Defaults to 60s.
		 * Set it comfortably above the slowest expected handler, or entries get stolen mid-processing.
		 */
		public Builder reclaimIdle(Duration reclaimIdle) {
			this.reclaimIdle = reclaimIdle;
			return this;
		}

		/** How often to look for stranded entries. Defaults to 30s. */
		public Builder reclaimInterval(Duration reclaimInterval) {
			this.reclaimInterval = reclaimInterval;
			return this;
		}

		/**
		 * How long {@link #close()} waits for an in-flight batch to finish, on top of {@code blockTimeout},
		 * before it falls back to interrupting. Defaults to 5s. Set it to at least
		 * {@code batchSize × your slowest handler}; an interrupted batch leaves its remaining entries
		 * pending for reclaim rather than acking them.
		 */
		public Builder closeTimeout(Duration closeTimeout) {
			this.closeTimeout = closeTimeout;
			return this;
		}

		public RedisStreamConsumer build() {
			return new RedisStreamConsumer(this);
		}
	}
}
