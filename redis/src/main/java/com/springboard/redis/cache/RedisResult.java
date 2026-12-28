package com.springboard.redis.cache;

import java.util.function.Function;

import org.redisson.api.RBatch;
import org.redisson.api.RFuture;

import com.google.common.base.Preconditions;

/**
 * A batched command whose reply the caller wants. Queue it with other commands through
 * {@link RedisClient#execute}, then read the reply with {@link #get()}:
 *
 * <pre>{@code
 * RedisResult<Optional<Profile>> profile = redis.getFromBucketAsync(profileKey, Profile.class);
 * RedisResult<Long> visits = redis.incrementCounterAsync(visitsKey);
 * redis.execute(List.of(profile, visits));
 * profile.get();
 * }</pre>
 *
 * <p>Single use: each {@link RedisClient#execute} run overwrites the reply it holds.
 */
public final class RedisResult<T> implements RedisCommand {

	private final Function<RBatch, RFuture<?>> queue;
	private final Function<Object, T> convert;
	private volatile RFuture<?> reply;

	RedisResult(Function<RBatch, RFuture<?>> queue, Function<Object, T> convert) {
		this.queue = queue;
		this.convert = convert;
	}

	@Override
	public void execute(RBatch batch) {
		reply = queue.apply(batch);
	}

	/**
	 * The reply, converted as the method that built this command describes.
	 *
	 * @throws IllegalStateException if {@link RedisClient#execute} hasn't run this command yet
	 * @throws java.util.concurrent.CompletionException if the batch failed
	 */
	public T get() {
		RFuture<?> sent = reply;
		Preconditions.checkState(sent != null && sent.isDone(), "RedisResult read before RedisClient.execute ran it");
		return convert.apply(sent.toCompletableFuture().join());
	}
}
