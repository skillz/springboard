package com.springboard.redis.messaging.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.springboard.redis.TestRedis;
import com.springboard.redis.cache.RedissonClientBuilder;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.api.stream.StreamReadArgs;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Covers {@link RedisStreamClient} against a real Redis.
 *
 * <p>Entries are written by the Node gateway and read here, so assertions check the raw field map
 * rather than a Java round trip.
 *
 * <p>Runs against Redis in Docker ({@link TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisStreamClientIntegrationTest {

	private static final String STREAM = "springboard-stream-it";
	private static final String GROUP = "springboard-stream-it-group";
	private static final int MAX_LEN = 100;
	private static final Duration BLOCK = Duration.ofMillis(100);

	private RedissonClient redissonClient;
	private RedisStreamClient streamClient;

	@BeforeAll
	void connect() {
		redissonClient = RedissonClientBuilder.builder()
				.uri(TestRedis.url())
				.applicationName("redis-stream-test")
				.build();
		streamClient = new RedisStreamClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		if (redissonClient != null) {
			redissonClient.shutdown();
		}
	}

	@BeforeEach
	void clearStream() {
		redissonClient.getStream(STREAM, StringCodec.INSTANCE).delete();
	}

	/** Fields must land as plain strings, readable by a non-Java consumer. */
	@Test
	void addStoresPlainStringFields() {
		Map<String, String> fields = Map.of(
				"user_id", "10000000001",
				"op", "comment.create",
				"payload", "{\"body\":\"hello\"}");

		String entryId = streamClient.add(STREAM, fields, MAX_LEN);

		RStream<String, String> stream = redissonClient.getStream(STREAM, StringCodec.INSTANCE);
		Map<StreamMessageId, Map<String, String>> entries = stream.read(StreamReadArgs.greaterThan(new StreamMessageId(0)));
		assertThat(entries).hasSize(1);
		assertThat(entries.values().iterator().next()).isEqualTo(fields);
		assertThat(entryId).isNotBlank();
	}

	/** The returned id is Redis's own, and ids increase with each append. */
	@Test
	void addReturnsIncreasingEntryIds() {
		String first = streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		String second = streamClient.add(STREAM, Map.of("n", "2"), MAX_LEN);

		assertThat(first).matches("\\d+-\\d+");
		assertThat(second).isGreaterThan(first);
	}

	/** Entries persist without a consumer — the property pub/sub lacks. */
	@Test
	void entriesPersistWithNoConsumer() {
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);

		assertThat(redissonClient.getStream(STREAM, StringCodec.INSTANCE).size()).isEqualTo(1);
	}

	/**
	 * MAXLEN ~ bounds growth, but loosely: Redis only drops whole macro-nodes (~100 entries), so a
	 * stream stays well over a small cap until enough nodes fill. Pick the cap for the worst case you
	 * can afford to lose, not as a precise limit.
	 */
	@Test
	void addTrimsApproximatelyNotExactly() {
		for (int i = 0; i < 1000; i++) {
			streamClient.add(STREAM, Map.of("n", String.valueOf(i)), 10);
		}

		long size = redissonClient.getStream(STREAM, StringCodec.INSTANCE).size();
		assertThat(size).isLessThan(1000);
		// >= the cap: MAXLEN ~ never trims below it, and only whole macro-nodes are dropped.
		assertThat(size).isGreaterThanOrEqualTo(10);
	}

	/** createGroup must tolerate being called on every boot. */
	@Test
	void createGroupIsIdempotent() {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.createGroup(STREAM, GROUP);

		assertThat(redissonClient.getStream(STREAM, StringCodec.INSTANCE).listGroups())
				.extracting("name")
				.containsExactly(GROUP);
	}

	/** Only BUSYGROUP is swallowed — any other Redis error must surface. */
	@Test
	void createGroupPropagatesOtherErrors() {
		String key = STREAM + "-wrongtype";
		redissonClient.getBucket(key, StringCodec.INSTANCE).set("not a stream");

		assertThatThrownBy(() -> streamClient.createGroup(key, GROUP))
				.isInstanceOf(RedisException.class);

		redissonClient.getBucket(key, StringCodec.INSTANCE).delete();
	}

	/** A group created on a missing stream creates the stream, so consumers can start before producers. */
	@Test
	void createGroupCreatesMissingStream() {
		String stream = STREAM + "-fresh";
		redissonClient.getStream(stream, StringCodec.INSTANCE).delete();

		streamClient.createGroup(stream, GROUP);

		assertThat(redissonClient.getStream(stream, StringCodec.INSTANCE).isExists()).isTrue();
	}

	/** readGroup returns the entry with its fields intact. */
	@Test
	void readGroupReturnsEntries() {
		streamClient.createGroup(STREAM, GROUP);
		Map<String, String> fields = Map.of("op", "comment.create", "user_id", "7");
		streamClient.add(STREAM, fields, MAX_LEN);

		Map<StreamMessageId, Map<String, String>> read =
				streamClient.readGroup(STREAM, GROUP, "consumer-1", 10, BLOCK);

		assertThat(read).hasSize(1);
		assertThat(read.values().iterator().next()).isEqualTo(fields);
	}

	/**
	 * The reason streams are used for the inbound hop: two consumers in one group split the entries
	 * instead of each getting a copy, so N pods do not each process the same message.
	 */
	@Test
	void consumersInAGroupSplitEntries() {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		streamClient.add(STREAM, Map.of("n", "2"), MAX_LEN);

		Map<StreamMessageId, Map<String, String>> first =
				streamClient.readGroup(STREAM, GROUP, "consumer-1", 1, BLOCK);
		Map<StreamMessageId, Map<String, String>> second =
				streamClient.readGroup(STREAM, GROUP, "consumer-2", 1, BLOCK);

		assertThat(first).hasSize(1);
		assertThat(second).hasSize(1);
		assertThat(first.keySet()).doesNotContainAnyElementsOf(second.keySet());
	}

	/** An unacked entry stays pending, which is what makes a crashed consumer's work recoverable. */
	@Test
	void unackedEntryStaysPending() {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		streamClient.readGroup(STREAM, GROUP, "consumer-1", 10, BLOCK);

		assertThat(redissonClient.getStream(STREAM, StringCodec.INSTANCE).getPendingInfo(GROUP).getTotal())
				.isEqualTo(1);
	}

	/** ack clears the entry from the pending list. */
	@Test
	void ackClearsPending() {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		Map<StreamMessageId, Map<String, String>> read =
				streamClient.readGroup(STREAM, GROUP, "consumer-1", 10, BLOCK);

		long acked = streamClient.ack(STREAM, GROUP, read.keySet().toArray(new StreamMessageId[0]));

		assertThat(acked).isEqualTo(1);
		assertThat(redissonClient.getStream(STREAM, StringCodec.INSTANCE).getPendingInfo(GROUP).getTotal())
				.isZero();
	}

	/** Entries already delivered are not handed out again, so a re-read does not double-process. */
	@Test
	void readGroupDoesNotRedeliverToSameConsumer() {
		streamClient.createGroup(STREAM, GROUP);
		streamClient.add(STREAM, Map.of("n", "1"), MAX_LEN);
		streamClient.readGroup(STREAM, GROUP, "consumer-1", 10, BLOCK);

		assertThat(streamClient.readGroup(STREAM, GROUP, "consumer-1", 10, BLOCK)).isEmpty();
	}

	/** An empty stream returns empty after blocking, rather than throwing or hanging. */
	@Test
	void readGroupReturnsEmptyWhenNothingWaiting() {
		streamClient.createGroup(STREAM, GROUP);

		assertThat(streamClient.readGroup(STREAM, GROUP, "consumer-1", 10, BLOCK)).isEmpty();
	}
}
