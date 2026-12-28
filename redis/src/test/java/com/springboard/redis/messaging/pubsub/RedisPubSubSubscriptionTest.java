package com.springboard.redis.messaging.pubsub;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.redisson.api.RTopic;

class RedisPubSubSubscriptionTest {

	private RTopic topicOn(String channel) {
		RTopic topic = mock(RTopic.class);
		when(topic.getChannelNames()).thenReturn(List.of(channel));
		return topic;
	}

	@Test
	void aFailedRemove_isLoggedNotThrown_andNotRetried() {
		RTopic topic = topicOn("events");
		doThrow(new IllegalStateException("connection lost")).when(topic).removeListener(7);
		java.util.concurrent.atomic.AtomicInteger stopped = new java.util.concurrent.atomic.AtomicInteger();
		RedisPubSubSubscription subscription = new RedisPubSubSubscription(topic, 7, stopped::incrementAndGet);

		assertThatCode(subscription::close).doesNotThrowAnyException();
		subscription.close();

		verify(topic, times(1)).removeListener(7);
		org.assertj.core.api.Assertions.assertThat(stopped).as("handler thread stopped once, even after a failed remove").hasValue(1);
	}

	@Test
	void concurrentCloses_removeTheListenerOnce() throws InterruptedException {
		RTopic topic = topicOn("events");
		RedisPubSubSubscription subscription = new RedisPubSubSubscription(topic, 3, () -> {
		});
		CountDownLatch go = new CountDownLatch(1);
		List<Thread> closers = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			closers.add(Thread.ofVirtual().start(() -> {
				try {
					go.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				subscription.close();
			}));
		}

		go.countDown();
		for (Thread closer : closers) {
			closer.join(5_000);
		}

		verify(topic, times(1)).removeListener(3);
	}
}
