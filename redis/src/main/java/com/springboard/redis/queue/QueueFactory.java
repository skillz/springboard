package com.springboard.redis.queue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.DisposableBean;

/**
 * Creates and owns the application's {@link Queue} instances. Builds each queue from the shared
 * {@link RedissonClient} and {@link QueueConfig}, caches one per name, and closes them all
 * on shutdown.
 *
 * <p>Inject this and call {@link #queue(String, Class)} to both produce
 * ({@code factory.queue("emails", Email.class).createJob(..).save()}) and consume
 * ({@code factory.queue("emails", Email.class).newWorker().handler(..).start()}). A queue name maps
 * to a single payload type for the lifetime of the application.
 */
@Slf4j
public class QueueFactory implements DisposableBean {

	private final RedissonClient client;
	private final QueueConfig props;
	private final Map<String, Queue<?>> queues = new ConcurrentHashMap<>();

	public QueueFactory(RedissonClient client, QueueConfig props) {
		this.client = client;
		this.props = props;
	}

	/** Get (creating on first use) the queue for {@code name}, bound to payload type {@code type}. */
	@SuppressWarnings("unchecked")
	public <T> Queue<T> queue(String name, Class<T> type) {
		return (Queue<T>) queues.computeIfAbsent(name, n -> Queue.create(n, type, settingsFor()));
	}

	private QueueSettings settingsFor() {
		return QueueSettings.builder()
				.redissonClient(client)
				.concurrency(props.getDefaultConcurrency())
				.stallInterval(props.getStallInterval())
				.nearTermWindow(props.getNearTermWindow())
				.delayedDebounce(props.getDelayedDebounce())
				.pollTimeout(props.getPollTimeout())
				.initialRedisFailureRetryDelay(props.getInitialRedisFailureRetryDelay())
				.closeTimeout(props.getCloseTimeout())
				.getEvents(props.isGetEvents())
				.sendEvents(props.isSendEvents())
				.storeJobs(props.isStoreJobs())
				.activateDelayedJobs(props.isActivateDelayedJobs())
				.removeOnSuccess(props.isRemoveOnSuccess())
				.removeOnFailure(props.isRemoveOnFailure())
				.redisScanCount(props.getRedisScanCount())
				.maxDelayedRaisePerRun(props.getMaxDelayedRaisePerRun())
				.eventDispatchQueueCapacity(props.getEventDispatchQueueCapacity())
				.saveAllChunkSize(props.getSaveAllChunkSize())
				.maxInFlightAsyncSaves(props.getMaxInFlightAsyncSaves())
				.build();
	}

	@Override
	public void destroy() {
		for (Queue<?> queue : queues.values()) {
			try {
				queue.close();
			} catch (RuntimeException e) {
				log.warn("failed closing queue '{}'", queue.name(), e);
			}
		}
	}
}
