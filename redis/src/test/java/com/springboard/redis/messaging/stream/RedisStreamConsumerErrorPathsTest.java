package com.springboard.redis.messaging.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.redisson.api.stream.StreamMessageId;
import org.redisson.client.RedisException;

/** The consumer's failure handling, against a mocked {@link RedisStreamClient}: no Redis needed. */
class RedisStreamConsumerErrorPathsTest {

	private final RedisStreamClient client = mock(RedisStreamClient.class);

	private RedisStreamConsumer consumer() {
		return RedisStreamConsumer.builder()
				.streamClient(client)
				.stream("orders")
				.group("billing")
				.consumer("pod-1")
				.handler(fields -> { })
				.blockTimeout(Duration.ofMillis(20))
				.errorBackoff(Duration.ofMillis(20))
				.reclaimInterval(Duration.ofMillis(20))
				.closeTimeout(Duration.ofMillis(200))
				.build();
	}

	@Test
	void failingReadsAndReclaims_backOffAndKeepTrying() {
		when(client.readGroup(any(), any(), any(), anyInt(), any())).thenThrow(new IllegalStateException("redis down"));
		when(client.autoClaim(any(), any(), any(), any(), any(), anyInt())).thenThrow(new IllegalStateException("redis down"));

		try (RedisStreamConsumer consumer = consumer()) {
			consumer.start();

			verify(client, timeout(2_000).atLeast(3)).readGroup(any(), any(), any(), anyInt(), any());
			verify(client, timeout(2_000).atLeast(3)).autoClaim(any(), any(), any(), any(), any(), anyInt());
		}
	}

	@Test
	void aVanishedGroup_isRecreatedByBothLoops() {
		RedisException noGroup = new RedisException("NOGROUP No such key 'orders' or consumer group 'billing'");
		when(client.readGroup(any(), any(), any(), anyInt(), any())).thenThrow(new RuntimeException("wrapped", noGroup));
		when(client.autoClaim(any(), any(), any(), any(), any(), anyInt())).thenThrow(noGroup);

		try (RedisStreamConsumer consumer = consumer()) {
			consumer.start();

			// once at the stream's end from start(), then from its start by each loop that hit NOGROUP
			verify(client, timeout(2_000).atLeast(2)).createGroupFromStart(eq("orders"), eq("billing"));
			verify(client).createGroup("orders", "billing");
		}
	}

	@Test
	void loopThreads_areNamedAfterTheStream() {
		AtomicReference<String> threadName = new AtomicReference<>();
		when(client.readGroup(any(), any(), any(), anyInt(), any())).thenAnswer(invocation -> {
			threadName.compareAndSet(null, Thread.currentThread().getName());
			return Map.of();
		});
		when(client.autoClaim(any(), any(), any(), any(), any(), anyInt())).thenReturn(new ClaimedEntries(Map.of(), RedisStreamClient.PENDING_START));

		try (RedisStreamConsumer consumer = consumer()) {
			consumer.start();

			verify(client, timeout(2_000).atLeast(1)).readGroup(any(), any(), any(), anyInt(), any());
			assertThat(threadName.get()).startsWith("redis-stream-orders-");
			verify(client, atLeast(1)).createGroup("orders", "billing");
		}
	}

	@Test
	void aReclaim_followsTheCursorAcrossPages_andStopsAtTheEnd() {
		StreamMessageId first = new StreamMessageId(1, 0);
		StreamMessageId second = new StreamMessageId(2, 0);
		StreamMessageId cursor = new StreamMessageId(2, 1);
		java.util.List<Map<String, String>> handled = new java.util.concurrent.CopyOnWriteArrayList<>();
		when(client.readGroup(any(), any(), any(), anyInt(), any())).thenReturn(Map.of());
		when(client.autoClaim(any(), any(), any(), any(), eq(RedisStreamClient.PENDING_START), anyInt()))
				.thenReturn(new ClaimedEntries(Map.of(first, Map.of("n", "1")), cursor));
		when(client.autoClaim(any(), any(), any(), any(), eq(cursor), anyInt()))
				.thenReturn(new ClaimedEntries(Map.of(second, Map.of("n", "2")), RedisStreamClient.PENDING_START));

		try (RedisStreamConsumer consumer = RedisStreamConsumer.builder().streamClient(client).stream("orders")
				.group("billing").consumer("pod-1").handler(handled::add).blockTimeout(Duration.ofMillis(20))
				.reclaimInterval(Duration.ofMillis(20)).batchSize(1).build()) {
			consumer.start();

			verify(client, timeout(2_000).atLeast(1)).autoClaim(any(), any(), any(), any(), eq(cursor), eq(1));
			verify(client, timeout(2_000).atLeast(1)).ack("orders", "billing", second);
			assertThat(handled).contains(Map.of("n", "1"), Map.of("n", "2"));
		}
	}

	@Test
	void aBatch_isAckedInOneCommand_leavingOutTheEntryThatFailed() {
		StreamMessageId one = new StreamMessageId(1, 0);
		StreamMessageId two = new StreamMessageId(2, 0);
		StreamMessageId three = new StreamMessageId(3, 0);
		Map<StreamMessageId, Map<String, String>> batch = new java.util.LinkedHashMap<>();
		batch.put(one, Map.of("n", "1"));
		batch.put(two, Map.of("n", "fail"));
		batch.put(three, Map.of("n", "3"));
		when(client.readGroup(any(), any(), any(), anyInt(), any())).thenReturn(batch).thenReturn(Map.of());
		when(client.autoClaim(any(), any(), any(), any(), any(), anyInt()))
				.thenReturn(new ClaimedEntries(Map.of(), RedisStreamClient.PENDING_START));

		try (RedisStreamConsumer consumer = RedisStreamConsumer.builder().streamClient(client).stream("orders")
				.group("billing").consumer("pod-1").blockTimeout(Duration.ofMillis(20)).handler(fields -> {
					if ("fail".equals(fields.get("n"))) {
						throw new IllegalStateException("boom");
					}
				}).build()) {
			consumer.start();

			verify(client, timeout(2_000)).ack("orders", "billing", one, three);
		}
	}
}
