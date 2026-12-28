package com.springboard.redis.messaging.pubsub;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

class MessageDispatcherTest {

	@Test
	void messagesRunInArrivalOrder_offTheCallersThread() {
		List<String> seen = new CopyOnWriteArrayList<>();
		List<Thread> threads = new CopyOnWriteArrayList<>();
		MessageDispatcher dispatcher = new MessageDispatcher("orders", 100, message -> {
			seen.add(message);
			threads.add(Thread.currentThread());
		});

		for (int i = 0; i < 50; i++) {
			dispatcher.offer("m" + i);
		}

		Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> seen.size() == 50);
		assertThat(seen).containsExactlyElementsOf(java.util.stream.IntStream.range(0, 50).mapToObj(i -> "m" + i).toList());
		assertThat(threads).allSatisfy(thread -> {
			assertThat(thread).isNotSameAs(Thread.currentThread());
			assertThat(thread.isVirtual()).isTrue();
		});
		dispatcher.close();
	}

	@Test
	void aFullBacklog_dropsAndCounts_insteadOfGrowing() throws Exception {
		CountDownLatch inHandler = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		List<String> seen = new CopyOnWriteArrayList<>();
		MessageDispatcher dispatcher = new MessageDispatcher("orders", 2, message -> {
			inHandler.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			seen.add(message);
		});

		dispatcher.offer("first");
		assertThat(inHandler.await(5, TimeUnit.SECONDS)).isTrue();
		for (int i = 0; i < 4; i++) {
			dispatcher.offer("later" + i);
		}

		assertThat(dispatcher.dropped()).isEqualTo(2);
		release.countDown();
		Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> seen.size() == 3);
		assertThat(seen).containsExactly("first", "later0", "later1");
		dispatcher.close();
	}

	@Test
	void close_stopsTheDrainer_evenIfTheHandlerSwallowsTheInterrupt() throws Exception {
		CountDownLatch inHandler = new CountDownLatch(1);
		List<String> seen = new CopyOnWriteArrayList<>();
		MessageDispatcher dispatcher = new MessageDispatcher("orders", 10, message -> {
			inHandler.countDown();
			try {
				Thread.sleep(200);
			} catch (InterruptedException swallowed) {
				// a handler that ignores interrupts
			}
			seen.add(message);
		});
		dispatcher.offer("a");
		assertThat(inHandler.await(5, TimeUnit.SECONDS)).isTrue();
		dispatcher.offer("b");

		dispatcher.close();
		dispatcher.offer("c");

		Thread.sleep(500);
		assertThat(seen).containsExactly("a");
	}
}
