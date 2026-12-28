package com.springboard.redis.messaging.stream;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.AutoClaimResult;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.api.stream.StreamCreateGroupArgs;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;

/**
 * Appends entries to Redis streams, and reads them through consumer groups so exactly one consumer
 * handles each entry.
 *
 * <p>Streams are durable, unlike pub/sub: entries persist until trimmed, so a consumer that is down
 * still gets them on restart. Use this when one consumer should act on a message; use
 * {@code RedisPubSubClient} to fan out to every listener.
 *
 * <p>Fields are plain strings, and every stream uses {@link StringCodec} so entries stay readable
 * by non-Java producers and consumers.
 */
@RequiredArgsConstructor
@Slf4j
public class RedisStreamClient {

	private static final String GROUP_EXISTS_ERROR = "BUSYGROUP";

	/** The start of a pending list, where a reclaim sweep begins. */
	public static final StreamMessageId PENDING_START = new StreamMessageId(0);

	private final RedissonClient redissonClient;

	/**
	 * Appends {@code fields} to the stream and returns the generated entry id.
	 *
	 * <p>{@code maxLen} caps the stream with {@code MAXLEN ~}. Trimming is approximate and cheap:
	 * Redis drops whole macro-nodes (~100 entries), so a stream can sit well above a small cap and is
	 * bounded only in the long run. Once trimming does kick in the oldest entries go, including
	 * unread ones — size the cap for the longest consumer outage you can afford.
	 */
	public String add(String stream, Map<String, String> fields, int maxLen) {
		StreamAddArgs<String, String> args =
				StreamAddArgs.entries(fields).trimNonStrict().maxLen(maxLen).noLimit();
		return getStream(stream).add(args).toString();
	}

	/**
	 * Creates the consumer group, creating the stream too if it does not exist yet. Safe to call on
	 * every boot — an existing group is left alone.
	 *
	 * <p>The group starts at the stream's current end, so entries already there are not delivered to
	 * it. Create the group before producers start if those entries matter.
	 */
	public void createGroup(String stream, String group) {
		createGroup(stream, group, StreamCreateGroupArgs.name(group).makeStream());
	}

	/**
	 * Creates the consumer group at the start of the stream, so every entry already in it is
	 * delivered; an existing group is left alone. For putting back a group that vanished with its
	 * stream: entries written since the stream was recreated were never seen by any group, and
	 * starting at the end would skip them.
	 */
	public void createGroupFromStart(String stream, String group) {
		createGroup(stream, group, StreamCreateGroupArgs.name(group).id(StreamMessageId.ALL).makeStream());
	}

	private void createGroup(String stream, String group, StreamCreateGroupArgs args) {
		try {
			getStream(stream).createGroup(args);
		} catch (RedisException e) {
			if (!StringUtils.contains(e.getMessage(), GROUP_EXISTS_ERROR)) {
				throw e;
			}
			log.debug("consumer group {} already exists on stream {}", group, stream);
		}
	}

	/**
	 * Reads up to {@code count} entries never delivered to {@code group}, blocking up to
	 * {@code blockTimeout} if none are waiting. Returns entry id to field map, empty if nothing
	 * arrived.
	 *
	 * <p>Redis hands each entry to exactly one consumer in the group and remembers it as pending
	 * until {@link #ack} — so a consumer that dies mid-work leaves it reclaimable rather than lost.
	 * Delivery is at-least-once, so handlers must be idempotent.
	 */
	public Map<StreamMessageId, Map<String, String>> readGroup(
			String stream, String group, String consumer, int count, Duration blockTimeout) {
		StreamReadGroupArgs args = StreamReadGroupArgs.neverDelivered()
				.count(count)
				.timeout(blockTimeout);
		return getStream(stream).readGroup(group, consumer, args);
	}

	/** Acknowledges entries so Redis drops them from the group's pending list. */
	public long ack(String stream, String group, StreamMessageId... ids) {
		return getStream(stream).ack(group, ids);
	}

	/**
	 * Transfers up to {@code count} entries idle longer than {@code minIdle} to {@code consumer},
	 * scanning the pending list from {@code from} ({@link #PENDING_START} to begin), and returns them
	 * with the position to continue from. Sweep the whole list by passing each page's
	 * {@link ClaimedEntries#nextId()} back until {@link ClaimedEntries#isLast()}: always starting over
	 * would claim the same oldest entries every time, and entries that keep failing at the head of the
	 * list would hide every stranded entry behind them.
	 *
	 * <p>An entry read but never acked stays pending against the consumer that took it, so a pod that
	 * dies mid-handler strands its work where no {@code readGroup} will ever return it. This is how
	 * another pod picks it up. {@code minIdle} is what separates a dead consumer from a slow one —
	 * too low and entries get stolen from pods still working on them.
	 */
	public ClaimedEntries autoClaim(
			String stream, String group, String consumer, Duration minIdle, StreamMessageId from, int count) {
		AutoClaimResult<String, String> claimed =
				getStream(stream).autoClaim(group, consumer, minIdle.toMillis(), TimeUnit.MILLISECONDS, from, count);
		return new ClaimedEntries(claimed.getMessages(), claimed.getNextId());
	}

	private RStream<String, String> getStream(String stream) {
		return redissonClient.getStream(stream, StringCodec.INSTANCE);
	}
}
