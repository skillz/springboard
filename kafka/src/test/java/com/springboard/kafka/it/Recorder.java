package com.springboard.kafka.it;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import org.slf4j.MDC;

import com.springboard.kafka.OrderMessage;

/** What a test listener saw: each delivery with the MDC it ran with, and a failure to throw on demand. */
public class Recorder {

	public record Delivery(OrderMessage message, Map<String, String> mdc, boolean virtualThread) {
	}

	private final BlockingQueue<Delivery> deliveries = new LinkedBlockingQueue<>();
	private final List<OrderMessage> handled = new CopyOnWriteArrayList<>();
	private final AtomicInteger count = new AtomicInteger();
	/** Given the message and its delivery number (1 for the first), the exception to throw, or null. */
	private volatile BiFunction<OrderMessage, Integer, RuntimeException> failure = (message, attempt) -> null;

	public void failWith(BiFunction<OrderMessage, Integer, RuntimeException> failure) {
		this.failure = failure;
	}

	public void deliver(OrderMessage message) {
		Map<String, String> mdc = MDC.getCopyOfContextMap();
		deliveries.add(new Delivery(message, mdc == null ? Map.of() : mdc, Thread.currentThread().isVirtual()));
		int attempt = count.incrementAndGet();
		RuntimeException exception = failure.apply(message, attempt);
		if (exception != null) {
			throw exception;
		}
		handled.add(message);
	}

	public BlockingQueue<Delivery> deliveries() {
		return deliveries;
	}

	public List<OrderMessage> handled() {
		return handled;
	}

	public int count() {
		return count.get();
	}
}
