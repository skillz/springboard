package com.springboard.redis.messaging.pubsub;

import com.springboard.exception.ObjectParserException;
import com.springboard.utils.DefaultObjectMapper;

import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.BaseStatusListener;
import org.redisson.api.options.PlainOptions;
import org.redisson.client.codec.StringCodec;

/**
 * Publishes and subscribes to Redis pub/sub channels, handling JSON serialization and listener
 * teardown.
 *
 * <p>Every topic uses {@link StringCodec} instead of the client's default {@code TypedJsonJackson3Codec}, which
 * would double-encode the payload and break non-Java subscribers. The global codec stays as-is —
 * Redis data-structure readers depend on it.
 *
 * <p>Pub/sub is fire-and-forget: every subscriber gets a copy, nothing is stored, and messages sent
 * while nobody is subscribed are lost. Use it to fan out to all listeners; use
 * {@code RedisStreamClient} when exactly one consumer should act.
 */
@RequiredArgsConstructor
@Slf4j
public class RedisPubSubClient {

	private final RedissonClient redissonClient;

	/**
	 * Serializes {@code payload} to JSON and publishes it. Null fields are dropped
	 * ({@code DefaultObjectMapper} is NON_NULL); use {@link #publishRaw} to send them.
	 *
	 * <p>Returns how many subscribers received it, which on a standalone server means 0 is "nobody was
	 * listening and the message is gone, not queued". <b>On Redis Cluster the count covers only
	 * subscribers attached to the publishing node</b>, so 0 there does not mean nobody received it —
	 * do not branch on it.
	 *
	 * @throws com.springboard.exception.ObjectParserException if {@code payload} cannot be serialized
	 */
	public long publish(String channel, Object payload) {
		return publishTopic(channel).publish(DefaultObjectMapper.convertObjectToJsonString(payload));
	}

	/**
	 * Publishes an already-serialized JSON string verbatim, for relaying a payload without a
	 * parse/re-serialize round trip. The caller owns its validity.
	 */
	public long publishRaw(String channel, String json) {
		return publishTopic(channel).publish(json);
	}

	/**
	 * Subscribes and deserializes each message to {@code type}. Close the returned handle to detach.
	 *
	 * <p>Redisson re-subscribes after a reconnect on its own, but messages sent during the outage are
	 * lost; see {@link #onSubscribed} if that matters. Each subscription runs its handler on a virtual
	 * thread of its own, in arrival order, so a slow handler delays only its own channel, not other
	 * channels, lock releases or the job queue's events. Messages wait in a backlog of
	 * {@value MessageDispatcher#DEFAULT_CAPACITY}; past that they're dropped with a WARN, so a handler
	 * slower than the publish rate loses messages instead of filling the heap. A message that fails to
	 * parse, or a handler that throws, is logged and skipped.
	 *
	 * <p>Every subscription takes one slot of the client's subscription budget
	 * ({@code subscription-connection-pool-size x subscriptions-per-connection}, 2,500 with the
	 * builder's defaults), which lock waiters and the job queue share. With the budget used up,
	 * subscribing throws {@code RedisTimeoutException}; prefer a few channels carrying a discriminated
	 * payload over a channel per entity.
	 *
	 * <p>Redis disconnects a subscriber whose unread output passes its {@code client-output-buffer-limit
	 * pubsub} (32 MB, or 8 MB for 60 s, by default), for example during a long GC pause on a busy
	 * channel; Redisson re-subscribes, and the messages in between are lost. Send ids rather than whole
	 * documents.
	 */
	public <T> RedisPubSubSubscription subscribe(String channel, Class<T> type, Consumer<T> handler) {
		return subscribeRaw(channel, json -> {
			try {
				handler.accept(DefaultObjectMapper.convertJsonStringToObject(json, type));
			} catch (ObjectParserException e) {
				log.error("dropping unparseable message on channel {}: {}", channel, e.getMessage());
			}
		});
	}

	/**
	 * Subscribes and hands over the raw JSON, for relaying it onward or for a channel carrying
	 * several shapes the handler discriminates itself. Same threading, backlog and error rules as
	 * {@link #subscribe}.
	 */
	public RedisPubSubSubscription subscribeRaw(String channel, Consumer<String> handler) {
		MessageDispatcher dispatcher = new MessageDispatcher(channel, MessageDispatcher.DEFAULT_CAPACITY, json -> {
			try {
				handler.accept(json);
			} catch (RuntimeException e) {
				log.error("handler failed for message on channel {}", channel, e);
			}
		});
		RTopic topic = getTopic(channel);
		int listenerId;
		try {
			listenerId = topic.addListener(String.class, (ch, json) -> dispatcher.offer(json));
		} catch (RuntimeException e) {
			dispatcher.close();
			throw e;
		}
		return new RedisPubSubSubscription(topic, listenerId, dispatcher::close);
	}

	/**
	 * Runs {@code action} on a virtual thread every time the subscription is established, including
	 * after a reconnect.
	 *
	 * <p><b>Register this before {@link #subscribe}.</b> Redis fires the subscribe event once per
	 * subscription, so a hook added afterwards misses the initial run and only sees reconnects — and
	 * the startup run is the one that matters most, since a pod that has just booted has missed
	 * everything published while it was down.
	 * The hook for re-reading a durable source, since messages sent during an outage are unrecoverable.
	 */
	public RedisPubSubSubscription onSubscribed(String channel, Runnable action) {
		RTopic topic = getTopic(channel);
		int listenerId = topic.addListener(new BaseStatusListener() {
			@Override
			public void onSubscribe(String subscribedChannel) {
				Thread.ofVirtual().name("redis-pubsub-subscribed-" + subscribedChannel).start(() -> {
					try {
						action.run();
					} catch (RuntimeException e) {
						log.error("onSubscribed action failed for channel {}", subscribedChannel, e);
					}
				});
			}
		});
		return new RedisPubSubSubscription(topic, listenerId, () -> {
		});
	}

	/** Without client-side retry: a PUBLISH re-sent after a reply timeout reaches every subscriber twice. */
	private RTopic publishTopic(String channel) {
		return redissonClient.getTopic(PlainOptions.name(channel).codec(StringCodec.INSTANCE).retryAttempts(0));
	}

	private RTopic getTopic(String channel) {
		return redissonClient.getTopic(channel, StringCodec.INSTANCE);
	}
}
