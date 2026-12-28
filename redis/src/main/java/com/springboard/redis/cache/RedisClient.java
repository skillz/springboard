package com.springboard.redis.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.redisson.api.BatchOptions;
import org.redisson.api.RBatch;
import org.redisson.api.RBucket;
import org.redisson.api.RMap;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RScript;
import org.redisson.api.RSet;
import org.redisson.api.RedissonClient;
import org.redisson.api.options.KeysOptions;
import org.redisson.api.options.OptionalOptions;
import org.redisson.api.options.PlainOptions;
import org.redisson.client.protocol.ScoredEntry;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.google.common.base.Preconditions;
import com.springboard.utils.DefaultObjectMapper;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis operations a service needs most, on the service's {@link RedissonClient}: buckets, maps
 * (hashes), sorted sets, sets, counters, bitmaps, key TTLs and Lua scripts. Each {@code *Async}
 * method returns a {@link RedisCommand} instead of running; {@link #execute(List)} sends a list of
 * them in one round-trip, and an {@code *Async} method that returns a {@link RedisResult} hands back
 * its reply after the batch ran. Reads take the class to convert to and go through
 * {@code DefaultObjectMapper}, so a value comes back as the class asked for.
 *
 * <p><strong>Retries.</strong> The client retries a command whose reply timed out (once, with the
 * builder's defaults), and Redis may have run the first attempt. That's harmless for a plain write,
 * so those keep the retry. A call whose effect or answer a second run would change is sent once
 * instead and throws on a timeout, its outcome unknown: Lua scripts, batches, the get-and-delete and
 * get-and-set reads, pops, and every add or remove that reports whether it changed something.
 * Increments are never retried by Redisson itself.
 *
 * <p>Members of sets and sorted sets, map fields and script arguments go through the client's JSON
 * codec, so a lookup matches only a value of the same Java shape that was written: the String
 * {@code "42"} and the Long {@code 42} are different members.
 */
@RequiredArgsConstructor
public class RedisClient {

	private static final ObjectMapper objectMapper = DefaultObjectMapper.getInstance();

	/** Keeps null properties, so {@link #putAllInMap} can tell a cleared field from an absent one. */
	private static final ObjectMapper allFieldsMapper = DefaultObjectMapper.getInstance().rebuild()
			.changeDefaultPropertyInclusion(inclusion -> inclusion.withValueInclusion(JsonInclude.Include.ALWAYS))
			.build();

	/**
	 * The highest bit offset {@code SETBIT} and {@code BITFIELD} accept: 2^32-1.
	 *
	 * <p>It is smaller than a typical user id, so a bitmap can't be indexed by one: an id-indexed
	 * bitmap needs a dense, small id space.
	 */
	private static final long MAX_BIT_OFFSET = 0xFFFF_FFFFL;

	/**
	 * The longest TTL accepted: a century. Redis rejects a {@code PEXPIRE} whose deadline would
	 * overflow its millisecond clock, and a "never expire" sentinel such as {@code ChronoUnit.FOREVER}
	 * would pass a positivity check and fail only once it reached Redis, after a script's earlier
	 * writes had run.
	 */
	private static final Duration MAX_TTL = Duration.ofDays(365L * 100);

	private final RedissonClient redissonClient;

	// --- Buckets ---

	/** Checks whether the key exists. */
	public boolean existsInBucket(String key) {
		return redissonClient.getBucket(key).isExists();
	}

	/** Sets the value; the key keeps no TTL. */
	public <T> void setInBucket(String key, T value) {
		redissonClient.getBucket(key).set(value);
	}

	/** Batched {@link #setInBucket}. */
	public <T> RedisCommand setInBucketAsync(String key, T value) {
		return batch -> batch.getBucket(key).setAsync(value);
	}

	/**
	 * Sets the value with the given TTL ({@code SET ... PX}).
	 *
	 * @throws IllegalArgumentException if {@code ttl} is null, under 1 ms or over a century
	 */
	public <T> void setInBucketWithTTL(String key, T value, Duration ttl) {
		requireValidTtl(ttl);
		redissonClient.getBucket(key).set(value, ttl);
	}

	/**
	 * Batched {@link #setInBucketWithTTL}; the TTL is checked when the command is built.
	 *
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}
	 */
	public <T> RedisCommand setInBucketWithTTLAsync(String key, T value, Duration ttl) {
		requireValidTtl(ttl);
		return batch -> batch.getBucket(key).setAsync(value, ttl);
	}

	/**
	 * Sets the value with the given TTL only if the key doesn't exist ({@code SET NX PX}), as one
	 * atomic step: the primitive for an idempotency key or a first-writer-wins claim.
	 *
	 * @return {@code true} if this call wrote the value
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}
	 */
	public <T> boolean setInBucketIfAbsent(String key, T value, Duration ttl) {
		requireValidTtl(ttl);
		return redissonClient.getBucket(key).setIfAbsent(value, ttl);
	}

	/**
	 * Batched {@link #setInBucketIfAbsent}; {@link RedisResult#get()} tells whether it wrote.
	 *
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}
	 */
	public <T> RedisResult<Boolean> setInBucketIfAbsentAsync(String key, T value, Duration ttl) {
		requireValidTtl(ttl);
		return new RedisResult<>(batch -> batch.getBucket(key).setIfAbsentAsync(value, ttl), Boolean.class::cast);
	}

	/** Replaces the value and leaves the key's TTL as it is ({@code SET KEEPTTL}). */
	public <T> void setInBucketKeepTtl(String key, T value) {
		redissonClient.getBucket(key).setAndKeepTTL(value);
	}

	/** Reads the value, converted to {@code tClass}; empty if the key is missing. */
	public <T> Optional<T> getFromBucket(String key, Class<T> tClass) {
		return Optional.ofNullable(convert(redissonClient.getBucket(key).get(), tClass));
	}

	/** Batched {@link #getFromBucket}. */
	public <T> RedisResult<Optional<T>> getFromBucketAsync(String key, Class<T> tClass) {
		return new RedisResult<>(batch -> batch.getBucket(key).getAsync(), raw -> Optional.ofNullable(convert(raw, tClass)));
	}

	/**
	 * Reads several keys ({@code MGET}). Missing keys are left out of the map, so the misses are
	 * {@code keys} minus {@code keySet()}. In cluster mode the keys are grouped per slot and read in
	 * several commands, so the read isn't one snapshot across slots. An empty collection answers
	 * without calling Redis.
	 */
	public <T> Map<String, T> getAllFromBuckets(Collection<String> keys, Class<T> tClass) {
		if (CollectionUtils.isEmpty(keys)) {
			return Map.of();
		}
		Map<String, Object> raw = redissonClient.getBuckets().get(keys.toArray(String[]::new));
		Map<String, T> values = new LinkedHashMap<>();
		keys.forEach(key -> Optional.ofNullable(raw.get(key)).ifPresent(value -> values.put(key, convert(value, tClass))));
		return values;
	}

	/**
	 * Reads the value and deletes the key as one atomic step, so exactly one caller observes a given
	 * value: the primitive for a one-shot token or a nonce. Sent once: if Redis doesn't answer in time
	 * it throws, and the key may or may not have been consumed.
	 */
	public <T> Optional<T> getAndDeleteFromBucket(String key, Class<T> tClass) {
		return Optional.ofNullable(convert(bucketOnce(key).getAndDelete(), tClass));
	}

	/**
	 * Replaces the value with a new TTL and returns the previous one, atomically. Sent once, as
	 * {@link #getAndDeleteFromBucket}: a retry would hand back the value this call just wrote.
	 *
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}
	 */
	public <T> Optional<T> getAndSetInBucket(String key, T value, Duration ttl, Class<T> tClass) {
		requireValidTtl(ttl);
		return Optional.ofNullable(convert(bucketOnce(key).getAndSet(value, ttl), tClass));
	}

	/**
	 * Reads the value and resets the key's TTL ({@code GETEX PX}), for a sliding expiry. A write
	 * command, so it runs on the master whatever the read mode.
	 *
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}
	 */
	public <T> Optional<T> getFromBucketAndExpire(String key, Duration ttl, Class<T> tClass) {
		requireValidTtl(ttl);
		return Optional.ofNullable(convert(redissonClient.getBucket(key).getAndExpire(ttl), tClass));
	}

	/** Deletes the key. */
	public void deleteBucket(String key) {
		redissonClient.getBucket(key).delete();
	}

	/** Batched {@link #deleteBucket}. */
	public RedisCommand deleteBucketAsync(String key) {
		return batch -> batch.getBucket(key).deleteAsync();
	}

	// --- Keys, of any type ---

	/** The key's remaining time to live; empty if the key is missing or never expires. */
	public Optional<Duration> getTtl(String key) {
		long millis = redissonClient.getBucket(key).remainTimeToLive();
		return millis < 0 ? Optional.empty() : Optional.of(Duration.ofMillis(millis));
	}

	/**
	 * Sets the key's TTL ({@code PEXPIRE}).
	 *
	 * @return {@code false} if the key doesn't exist
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}; a zero {@code PEXPIRE} would
	 *     delete the key
	 */
	public boolean expire(String key, Duration ttl) {
		requireValidTtl(ttl);
		return redissonClient.getBucket(key).expire(ttl);
	}

	/**
	 * Batched {@link #expire}, to pin a TTL in the same round-trip as a write.
	 *
	 * @throws IllegalArgumentException as {@link #expire}
	 */
	public RedisCommand expireAsync(String key, Duration ttl) {
		requireValidTtl(ttl);
		return batch -> batch.getBucket(key).expireAsync(ttl);
	}

	/**
	 * Removes the key's TTL ({@code PERSIST}).
	 *
	 * @return {@code false} if the key is missing or had no TTL
	 */
	public boolean persist(String key) {
		return redissonClient.getBucket(key).clearExpire();
	}

	/**
	 * Deletes the keys and returns how many existed. In cluster mode the keys are deleted per slot,
	 * not atomically across slots. Sent once, so the count is exact or the call throws.
	 */
	public long deleteKeys(String... keys) {
		if (keys.length == 0) {
			return 0;
		}
		return redissonClient.getKeys(KeysOptions.defaults().retryAttempts(0)).delete(keys);
	}

	/** How many of the keys exist; a key named twice counts twice, as in {@code EXISTS}. */
	public long countExisting(String... keys) {
		if (keys.length == 0) {
			return 0;
		}
		return redissonClient.getKeys().countExists(keys);
	}

	// --- Maps (hashes) ---

	/** Checks whether the key exists. */
	public boolean existsInMap(String key) {
		return redissonClient.getMap(key).isExists();
	}

	/** Checks whether the map holds the field. */
	public boolean existsHashInMap(String key, String hashKey) {
		RMap<String, Object> rMap = redissonClient.getMap(key);
		return rMap.containsKey(hashKey);
	}

	/** Sets one field ({@code HSET}). */
	public <T> void putInMap(String key, String field, T value) {
		redissonClient.getMap(key).fastPut(field, value);
	}

	/** Batched {@link #putInMap}. */
	public <T> RedisCommand putInMapAsync(String key, String field, T value) {
		return batch -> batch.getMap(key).fastPutAsync(field, value);
	}

	/**
	 * Sets one field only if the map doesn't hold it ({@code HSETNX}).
	 *
	 * @return {@code true} if this call wrote the field
	 */
	public <T> boolean putInMapIfAbsent(String key, String field, T value) {
		return redissonClient.getMap(key).fastPutIfAbsent(field, value);
	}

	/**
	 * Adds {@code delta} to a numeric field and returns the new value, atomically on the server. A
	 * missing field counts from 0. Runs as {@code HINCRBYFLOAT}, exact for any whole number up to
	 * 2^53.
	 */
	public long incrementInMap(String key, String field, long delta) {
		RMap<String, Object> rMap = redissonClient.getMap(key);
		return ((Number) rMap.addAndGet(field, delta)).longValue();
	}

	/** Batched {@link #incrementInMap}; {@link RedisResult#get()} is the new value. */
	public RedisResult<Long> incrementInMapAsync(String key, String field, long delta) {
		return new RedisResult<>(batch -> batch.<String, Object>getMap(key).addAndGetAsync(field, delta),
				raw -> ((Number) raw).longValue());
	}

	/**
	 * Writes every property of {@code object} into the map, merging with the fields it already has. A
	 * property that is {@code null} removes its field, so a cleared property doesn't leave the old
	 * value behind; the writes and removals are one atomic step. A class annotated to leave nulls out
	 * of its JSON keeps those fields. An object with no properties changes nothing.
	 */
	public <T> void putAllInMap(String key, T object) {
		FieldWrites writes = fieldWrites(object);
		if (writes.cleared().isEmpty()) {
			if (!writes.values().isEmpty()) {
				redissonClient.getMap(key).putAll(writes.values());
			}
			return;
		}
		writeFields(key, writes, null);
	}

	/** Batched {@link #putAllInMap}, pipelined rather than atomic. */
	public <T> RedisCommand putAllInMapAsync(String key, T object) {
		FieldWrites writes = fieldWrites(object);
		return batch -> queueFieldWrites(batch, key, writes);
	}

	/**
	 * {@link #putAllInMap} and a TTL pin, in one atomic server-side script, so a crash between the
	 * write and the {@code PEXPIRE} can't leave a hash that never expires. The TTL is re-pinned on
	 * every call, so a hash written repeatedly lives from its latest write.
	 *
	 * <p>An object with no properties writes nothing and leaves the key and its TTL as they were.
	 *
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}; checked before any Redis call
	 */
	public <T> void putAllInMapWithTTL(String key, T object, Duration ttl) {
		requireValidTtl(ttl);
		FieldWrites writes = fieldWrites(object);
		if (writes.isEmpty()) {
			return;
		}
		writeFields(key, writes, ttl);
	}

	/**
	 * Batched {@link #putAllInMapWithTTL}: the field writes and the {@code PEXPIRE} ship in one
	 * round-trip but are pipelined, not atomic. Use the sync variant when the TTL must be atomic with
	 * the write. An object with no properties queues nothing, as the sync variant writes nothing.
	 *
	 * @throws IllegalArgumentException as {@link #putAllInMapWithTTL}, when the command is built
	 */
	public <T> RedisCommand putAllInMapWithTTLAsync(String key, T object, Duration ttl) {
		requireValidTtl(ttl);
		FieldWrites writes = fieldWrites(object);
		return batch -> {
			if (!writes.isEmpty()) {
				queueFieldWrites(batch, key, writes);
				batch.getMap(key).expireAsync(ttl);
			}
		};
	}

	/** Reads the whole map ({@code HGETALL}), converted to {@code tClass}; empty if the key is missing. */
	public <T> Optional<T> getAllFromMap(String key, Class<T> tClass) {
		return getAllFromMap(key, tClass, new ArrayList<>());
	}

	/**
	 * Reads the given fields ({@code HMGET}), or the whole map when {@code projections} is empty,
	 * converted to {@code tClass}. Empty if the key is missing or none of the fields exist.
	 */
	public <T> Optional<T> getAllFromMap(String key, Class<T> tClass, List<String> projections) {
		RMap<String, Object> rMap = redissonClient.getMap(key);
		Map<String, Object> rawMap = CollectionUtils.isNotEmpty(projections)
				? rMap.getAll(new HashSet<>(projections))
				: rMap.readAllMap();
		if (MapUtils.isEmpty(rawMap)) {
			return Optional.empty();
		}
		return Optional.ofNullable(objectMapper.convertValue(rawMap, tClass));
	}

	/** Reads one field ({@code HGET}); empty if the key, the field, or the field name is missing. */
	public <T> Optional<T> getValueFromMap(String key, String field, Class<T> tClass) {
		if (StringUtils.isEmpty(field)) {
			return Optional.empty();
		}
		return Optional.ofNullable(convert(redissonClient.getMap(key).get(field), tClass));
	}

	/** Batched {@link #getValueFromMap}. */
	public <T> RedisResult<Optional<T>> getValueFromMapAsync(String key, String field, Class<T> tClass) {
		return new RedisResult<>(batch -> batch.getMap(key).getAsync(field), raw -> Optional.ofNullable(convert(raw, tClass)));
	}

	/**
	 * Removes the given fields ({@code HDEL}), leaving the rest of the map. A missing key or field is
	 * a no-op. Use it instead of {@link #deleteMap} when a hash holds independent entries per key.
	 */
	public void removeFromMap(String key, String... fields) {
		redissonClient.getMap(key).fastRemove(fields);
	}

	/** Batched {@link #removeFromMap}. */
	public RedisCommand removeFromMapAsync(String key, String... fields) {
		return batch -> batch.getMap(key).fastRemoveAsync(fields);
	}

	/** Deletes the map. */
	public void deleteMap(String key) {
		redissonClient.getMap(key).delete();
	}

	/** Batched {@link #deleteMap}. */
	public RedisCommand deleteMapAsync(String key) {
		return batch -> batch.getMap(key).deleteAsync();
	}

	// --- Sorted sets ---

	/** Adds the value with score = the current epoch millis. */
	public <T> void addToSortedSet(String key, T value) {
		addToSortedSetWithScore(key, value, System.currentTimeMillis());
	}

	/** Batched {@link #addToSortedSet}; the score is taken when the batch runs, not when this is built. */
	public <T> RedisCommand addToSortedSetAsync(String key, T value) {
		return batch -> batch.getScoredSortedSet(key).addAsync(System.currentTimeMillis(), value);
	}

	/**
	 * Adds the value with the given score, or updates its score. A score is a double: epoch millis
	 * are exact, epoch nanos are not.
	 */
	public <T> void addToSortedSetWithScore(String key, T value, double score) {
		redissonClient.getScoredSortedSet(key).add(score, value);
	}

	/** Batched {@link #addToSortedSetWithScore}. */
	public <T> RedisCommand addToSortedSetWithScoreAsync(String key, T value, double score) {
		return batch -> batch.getScoredSortedSet(key).addAsync(score, value);
	}

	/** Adds every value with its score. */
	public void addAllToSortedSet(String key, Map<?, Double> values) {
		redissonClient.getScoredSortedSet(key).addAll(new LinkedHashMap<Object, Double>(values));
	}

	/** Batched {@link #addAllToSortedSet}. */
	public RedisCommand addAllToSortedSetAsync(String key, Map<?, Double> values) {
		Map<Object, Double> copy = new LinkedHashMap<>(values);
		return batch -> batch.getScoredSortedSet(key).addAllAsync(copy);
	}

	/**
	 * Adds the value only if it isn't a member ({@code ZADD NX}).
	 *
	 * @return {@code true} if this call added it
	 */
	public <T> boolean addToSortedSetIfAbsent(String key, T value, double score) {
		return this.<T>sortedSetOnce(key).addIfAbsent(score, value);
	}

	/**
	 * Adds the value, or raises its score, only if {@code score} is higher than its current one
	 * ({@code ZADD GT}): a high-score table that keeps each member's best.
	 *
	 * @return {@code true} if this call added the value or raised its score
	 */
	public <T> boolean addToSortedSetIfGreater(String key, T value, double score) {
		return this.<T>sortedSetOnce(key).addIfGreater(score, value);
	}

	/** Every value in ascending score order ({@code ZRANGE}); empty if the key is missing. */
	public <T> List<T> getAllFromSortedSetAscending(String key, Class<T> tClass) {
		return convertAll(redissonClient.getScoredSortedSet(key).valueRange(0, -1), tClass);
	}

	/** Every value in descending score order; empty if the key is missing. */
	public <T> List<T> getAllFromSortedSetDescending(String key, Class<T> tClass) {
		return convertAll(redissonClient.getScoredSortedSet(key).valueRangeReversed(0, -1), tClass);
	}

	/**
	 * Values with their scores, ranks {@code start} to {@code end} in ascending score order
	 * ({@code ZRANGE ... WITHSCORES}). Ranks count from 0, and negative ranks count from the end:
	 * {@code 0, -1} is the whole set.
	 */
	public <T> List<ScoredValue<T>> getValuesWithScoresAscending(String key, int start, int end, Class<T> tClass) {
		return scored(redissonClient.getScoredSortedSet(key).entryRange(start, end), tClass);
	}

	/** {@link #getValuesWithScoresAscending} in descending score order: {@code 0, 9} is a top ten. */
	public <T> List<ScoredValue<T>> getValuesWithScoresDescending(String key, int start, int end, Class<T> tClass) {
		return scored(redissonClient.getScoredSortedSet(key).entryRangeReversed(start, end), tClass);
	}

	/**
	 * Values whose score is in {@code [min, max]}, ascending, skipping {@code offset} and returning at
	 * most {@code count} ({@code ZRANGE ... BYSCORE LIMIT}). Pass {@link Double#NEGATIVE_INFINITY} or
	 * {@link Double#POSITIVE_INFINITY} for an open end. A count is required because an unbounded
	 * range over a big set blocks Redis.
	 *
	 * @throws IllegalArgumentException if {@code offset} is negative or {@code count} isn't positive
	 */
	public <T> List<T> getRangeByScore(String key, double min, double max, int offset, int count, Class<T> tClass) {
		requireValidPage(offset, count);
		return convertAll(redissonClient.getScoredSortedSet(key).valueRange(min, true, max, true, offset, count), tClass);
	}

	/** {@link #getRangeByScore} in descending score order. */
	public <T> List<T> getRangeByScoreDescending(String key, double min, double max, int offset, int count, Class<T> tClass) {
		requireValidPage(offset, count);
		return convertAll(redissonClient.getScoredSortedSet(key).valueRangeReversed(min, true, max, true, offset, count), tClass);
	}

	/** {@link #getRangeByScore} with each value's score. */
	public <T> List<ScoredValue<T>> getRangeByScoreWithScores(String key, double min, double max, int offset, int count,
			Class<T> tClass) {
		requireValidPage(offset, count);
		return scored(redissonClient.getScoredSortedSet(key).entryRange(min, true, max, true, offset, count), tClass);
	}

	/** {@link #getRangeByScoreDescending} with each value's score. */
	public <T> List<ScoredValue<T>> getRangeByScoreWithScoresDescending(String key, double min, double max, int offset,
			int count, Class<T> tClass) {
		requireValidPage(offset, count);
		return scored(redissonClient.getScoredSortedSet(key).entryRangeReversed(min, true, max, true, offset, count), tClass);
	}

	/** The member's score ({@code ZSCORE}); empty if it isn't a member. */
	public Optional<Double> getScore(String key, Object member) {
		return Optional.ofNullable(redissonClient.getScoredSortedSet(key).getScore(member));
	}

	/** Batched {@link #getScore}. */
	public RedisResult<Optional<Double>> getScoreAsync(String key, Object member) {
		return new RedisResult<>(batch -> batch.getScoredSortedSet(key).getScoreAsync(member),
				raw -> Optional.ofNullable((Double) raw));
	}

	/** Each member's score, in the order given ({@code ZMSCORE}); empty for a member that isn't in the set. */
	public List<Optional<Double>> getScores(String key, List<?> members) {
		if (CollectionUtils.isEmpty(members)) {
			return List.of();
		}
		RScoredSortedSet<Object> sortedSet = redissonClient.getScoredSortedSet(key);
		return sortedSet.getScore(new ArrayList<Object>(members)).stream().map(Optional::ofNullable).toList();
	}

	/** The member's rank in ascending score order, from 0 ({@code ZRANK}); empty if it isn't a member. */
	public Optional<Integer> getRank(String key, Object member) {
		return Optional.ofNullable(redissonClient.getScoredSortedSet(key).rank(member));
	}

	/** The member's rank in descending score order, from 0 ({@code ZREVRANK}): a leaderboard position. */
	public Optional<Integer> getReverseRank(String key, Object member) {
		return Optional.ofNullable(redissonClient.getScoredSortedSet(key).revRank(member));
	}

	/**
	 * Adds {@code delta} to the member's score and returns the new score, atomically on the server
	 * ({@code ZINCRBY}). A missing member starts from 0.
	 */
	public double incrementScore(String key, Object member, double delta) {
		return redissonClient.getScoredSortedSet(key).addScore(member, delta);
	}

	/** Batched {@link #incrementScore}; {@link RedisResult#get()} is the new score. */
	public RedisResult<Double> incrementScoreAsync(String key, Object member, double delta) {
		return new RedisResult<>(batch -> batch.getScoredSortedSet(key).addScoreAsync(member, delta),
				raw -> ((Number) raw).doubleValue());
	}

	/**
	 * Removes the members ({@code ZREM}).
	 *
	 * @return {@code true} if at least one was a member
	 */
	public boolean removeFromSortedSet(String key, Object... members) {
		if (members.length == 0) {
			return false;
		}
		return sortedSetOnce(key).removeAll(Arrays.asList(members));
	}

	/** Batched {@link #removeFromSortedSet}. */
	public RedisCommand removeFromSortedSetAsync(String key, Object... members) {
		List<Object> toRemove = Arrays.asList(members);
		return batch -> batch.getScoredSortedSet(key).removeAllAsync(toRemove);
	}

	/**
	 * Removes ranks {@code start} to {@code end} in ascending score order ({@code ZREMRANGEBYRANK})
	 * and returns how many went.
	 */
	public int removeRangeByRank(String key, int start, int end) {
		return sortedSetOnce(key).removeRangeByRank(start, end);
	}

	/** Batched {@link #removeRangeByRank}. */
	public RedisCommand removeRangeByRankAsync(String key, int start, int end) {
		return batch -> batch.getScoredSortedSet(key).removeRangeByRankAsync(start, end);
	}

	/**
	 * Removes members whose score is in {@code [min, max]} ({@code ZREMRANGEBYSCORE}) and returns how
	 * many went: with epoch-millis scores, {@code (NEGATIVE_INFINITY, now - window)} expires a sliding
	 * window.
	 */
	public int removeRangeByScore(String key, double min, double max) {
		return sortedSetOnce(key).removeRangeByScore(min, true, max, true);
	}

	/** Batched {@link #removeRangeByScore}. */
	public RedisCommand removeRangeByScoreAsync(String key, double min, double max) {
		return batch -> batch.getScoredSortedSet(key).removeRangeByScoreAsync(min, true, max, true);
	}

	/**
	 * Keeps the {@code n} highest-scored members and removes the rest, returning how many went: caps a
	 * leaderboard or a recent-items list.
	 *
	 * @throws IllegalArgumentException if {@code n} is negative
	 */
	public int trimSortedSetToTop(String key, int n) {
		Preconditions.checkArgument(n >= 0, "n must not be negative, was %s", n);
		return removeRangeByRank(key, 0, -(n + 1));
	}

	/** The number of members ({@code ZCARD}); 0 if the key is missing. */
	public int getSortedSetSize(String key) {
		return redissonClient.getScoredSortedSet(key).size();
	}

	/** The number of members whose score is in {@code [min, max]} ({@code ZCOUNT}). */
	public int countInScoreRange(String key, double min, double max) {
		return redissonClient.getScoredSortedSet(key).count(min, true, max, true);
	}

	/**
	 * Removes and returns up to {@code count} lowest-scored members with their scores
	 * ({@code ZPOPMIN}), atomically. Sent once: a retry would pop a second batch the caller never sees.
	 *
	 * @throws IllegalArgumentException if {@code count} isn't positive
	 */
	public <T> List<ScoredValue<T>> popLowest(String key, int count, Class<T> tClass) {
		Preconditions.checkArgument(count > 0, "count must be positive, was %s", count);
		return scored(sortedSetOnce(key).pollFirstEntries(count), tClass);
	}

	/** {@link #popLowest} from the highest-scored end ({@code ZPOPMAX}). */
	public <T> List<ScoredValue<T>> popHighest(String key, int count, Class<T> tClass) {
		Preconditions.checkArgument(count > 0, "count must be positive, was %s", count);
		return scored(sortedSetOnce(key).pollLastEntries(count), tClass);
	}

	/** Deletes the sorted set. */
	public void deleteSortedSet(String key) {
		redissonClient.getScoredSortedSet(key).delete();
	}

	/** Batched {@link #deleteSortedSet}. */
	public RedisCommand deleteSortedSetAsync(String key) {
		return batch -> batch.getScoredSortedSet(key).deleteAsync();
	}

	// --- Sets ---

	/**
	 * Adds the member ({@code SADD}).
	 *
	 * @return {@code true} if it wasn't a member
	 */
	public <T> boolean addToSet(String key, T member) {
		return this.<T>setOnce(key).add(member);
	}

	/** Batched {@link #addToSet}. */
	public <T> RedisCommand addToSetAsync(String key, T member) {
		return batch -> batch.getSet(key).addAsync(member);
	}

	/** Adds the members and returns how many were new. */
	public int addAllToSet(String key, Collection<?> members) {
		if (CollectionUtils.isEmpty(members)) {
			return 0;
		}
		return this.setOnce(key).addAllCounted(members);
	}

	/**
	 * Removes the members ({@code SREM}).
	 *
	 * @return {@code true} if at least one was a member
	 */
	public boolean removeFromSet(String key, Object... members) {
		if (members.length == 0) {
			return false;
		}
		return setOnce(key).removeAll(Arrays.asList(members));
	}

	/** Batched {@link #removeFromSet}. */
	public RedisCommand removeFromSetAsync(String key, Object... members) {
		List<Object> toRemove = Arrays.asList(members);
		return batch -> batch.getSet(key).removeAllAsync(toRemove);
	}

	/** Checks whether the value is a member ({@code SISMEMBER}). */
	public boolean isMemberOfSet(String key, Object member) {
		return redissonClient.getSet(key).contains(member);
	}

	/** The candidates that are members ({@code SMISMEMBER}), converted to {@code tClass}. */
	public <T> Set<T> getMembersPresentInSet(String key, Collection<T> candidates, Class<T> tClass) {
		if (CollectionUtils.isEmpty(candidates)) {
			return Set.of();
		}
		RSet<Object> set = redissonClient.getSet(key);
		return new LinkedHashSet<>(convertAll(set.containsEach(new ArrayList<Object>(candidates)), tClass));
	}

	/**
	 * Every member ({@code SMEMBERS}), converted to {@code tClass}. Reads the whole set in one
	 * command, so keep it for small sets.
	 */
	public <T> Set<T> getAllFromSet(String key, Class<T> tClass) {
		return new LinkedHashSet<>(convertAll(redissonClient.getSet(key).readAll(), tClass));
	}

	/** The number of members ({@code SCARD}); 0 if the key is missing. */
	public int getSetSize(String key) {
		return redissonClient.getSet(key).size();
	}

	/** Deletes the set. */
	public void deleteSet(String key) {
		redissonClient.getSet(key).delete();
	}

	/** Batched {@link #deleteSet}. */
	public RedisCommand deleteSetAsync(String key) {
		return batch -> batch.getSet(key).deleteAsync();
	}

	// --- Counters (atomic longs) ---

	/** The counter's value; 0 if the key is missing. */
	public long getCounter(String key) {
		return redissonClient.getAtomicLong(key).get();
	}

	/** Batched {@link #getCounter}. */
	public RedisResult<Long> getCounterAsync(String key) {
		return new RedisResult<>(batch -> batch.getAtomicLong(key).getAsync(), Long.class::cast);
	}

	/** Adds 1 and returns the new value ({@code INCR}). */
	public long incrementCounter(String key) {
		return redissonClient.getAtomicLong(key).incrementAndGet();
	}

	/** Batched {@link #incrementCounter}; {@link RedisResult#get()} is the new value. */
	public RedisResult<Long> incrementCounterAsync(String key) {
		return new RedisResult<>(batch -> batch.getAtomicLong(key).incrementAndGetAsync(), Long.class::cast);
	}

	/** Adds {@code delta} (negative to subtract) and returns the new value ({@code INCRBY}). */
	public long incrementCounterBy(String key, long delta) {
		return redissonClient.getAtomicLong(key).addAndGet(delta);
	}

	/** Batched {@link #incrementCounterBy}. */
	public RedisResult<Long> incrementCounterByAsync(String key, long delta) {
		return new RedisResult<>(batch -> batch.getAtomicLong(key).addAndGetAsync(delta), Long.class::cast);
	}

	/** Subtracts 1 and returns the new value ({@code DECR}). */
	public long decrementCounter(String key) {
		return redissonClient.getAtomicLong(key).decrementAndGet();
	}

	/**
	 * Adds 1 and pins the TTL when the counter has none, in one atomic script: the fixed-window
	 * rate-limit primitive. The window starts at the increment that creates the counter; later
	 * increments inside it keep that TTL. A counter that exists without a TTL (written by
	 * {@link #incrementCounter}, say) gets one here, so its window can't stay open forever.
	 *
	 * <p>Sent once: a retried increment would count twice, so a timeout throws instead.
	 *
	 * @throws IllegalArgumentException as {@link #setInBucketWithTTL}; a zero TTL would delete the
	 *     counter right after the increment, so every call would return 1
	 */
	public long incrementCounterWithTTL(String key, Duration ttl) {
		requireValidTtl(ttl);
		String script = """
				local v = redis.call('INCR', KEYS[1])
				if v == 1 or redis.call('PTTL', KEYS[1]) == -1 then
				  redis.call('PEXPIRE', KEYS[1], ARGV[1])
				end
				return v
				""";
		return runScript(scriptOnce(), script, RScript.ReturnType.LONG, List.of(key), Long.class, ttl.toMillis());
	}

	/**
	 * Batched {@link #incrementCounterWithTTL}: the {@code INCR} and a {@code PEXPIRE NX} ship in one
	 * round-trip but are pipelined, not atomic. {@link RedisResult#get()} is the new value.
	 *
	 * @throws IllegalArgumentException as {@link #incrementCounterWithTTL}, when the command is built
	 */
	public RedisResult<Long> incrementCounterWithTTLAsync(String key, Duration ttl) {
		requireValidTtl(ttl);
		return new RedisResult<>(batch -> {
			var counter = batch.getAtomicLong(key);
			var incremented = counter.incrementAndGetAsync();
			counter.expireIfNotSetAsync(ttl);
			return incremented;
		}, Long.class::cast);
	}

	// --- Bitmaps ---

	/**
	 * Reads one bit; {@code false} for a missing key, which Redis reads as all zeroes. For several
	 * offsets use {@link #getBits}, one round-trip for all of them.
	 */
	public boolean getBit(String key, Long offset) {
		return redissonClient.getBitSet(key).get(offset);
	}

	/**
	 * Reads several bits of one bitmap in one round-trip, in the order asked for. An empty list
	 * answers without calling Redis.
	 *
	 * <p>This issues {@code BITFIELD}, which Redis classifies as a write, so under
	 * {@code ReadMode.SLAVE} it's routed to a replica and fails with {@code -READONLY}. Springboard's
	 * default read mode is {@code MASTER}.
	 */
	public List<Boolean> getBits(String key, List<Long> offsets) {
		if (CollectionUtils.isEmpty(offsets)) {
			return List.of();
		}
		long[] indexes = new long[offsets.size()];
		for (int i = 0; i < offsets.size(); i++) {
			indexes[i] = offsets.get(i);
		}
		boolean[] bits = redissonClient.getBitSet(key).get(indexes);
		List<Boolean> result = new ArrayList<>(bits.length);
		for (boolean bit : bits) {
			result.add(bit);
		}
		return result;
	}

	/**
	 * Sets one bit, creating the key if it doesn't exist, and leaves the key's TTL alone. A bitmap is
	 * sized by its highest set bit: offset 1,000,000 allocates 125 KB for the key. For a bitmap cache
	 * that is valid only once fully built, use {@link #setBitIfExists}.
	 *
	 * @throws IllegalArgumentException if {@code offset} is null or outside {@code [0, 2^32-1]}
	 */
	public void setBit(String key, Long offset, Boolean value) {
		requireValidOffset(offset);
		redissonClient.getBitSet(key).set(offset, value);
	}

	/**
	 * Batched {@link #setBit}.
	 *
	 * @throws IllegalArgumentException as {@link #setBit}, when the command is built
	 */
	public RedisCommand setBitAsync(String key, Long offset, Boolean value) {
		requireValidOffset(offset);
		return batch -> batch.getBitSet(key).setAsync(offset, value);
	}

	/**
	 * Sets one bit only if the key exists, as one server-side step, so a write can't resurrect a
	 * bitmap cache that was never populated. The TTL is left alone.
	 *
	 * @return {@code true} if the bit was written, {@code false} if the key didn't exist
	 * @throws IllegalArgumentException if {@code offset} is null or outside {@code [0, 2^32-1]}
	 */
	public boolean setBitIfExists(String key, Long offset, Boolean value) {
		requireValidOffset(offset);
		String script = """
				if redis.call('EXISTS', KEYS[1]) == 0 then
				  return 0
				end
				redis.call('SETBIT', KEYS[1], ARGV[1], ARGV[2])
				return 1
				""";
		Long written = runScript(redissonClient.getScript(), script, RScript.ReturnType.LONG, List.of(key), Long.class,
				offset, Boolean.TRUE.equals(value) ? 1 : 0);
		return Long.valueOf(1L).equals(written);
	}

	/**
	 * Replaces the whole bitmap with exactly the given offsets and pins its TTL, in one atomic script,
	 * so no reader sees a half-built bitmap and no crash leaves the key without a TTL.
	 *
	 * <p>An empty collection still creates the key, holding one zero byte, so "built and empty" can be
	 * told from "never built". Each offset is one call inside the script, which blocks Redis while it
	 * runs: chunk a rebuild of many thousands of offsets. Every argument is checked before the first
	 * Redis call, because Redis Lua doesn't roll back; the {@code PEXPIRE} still runs before the loop,
	 * so even an unforeseen error leaves a key that expires.
	 *
	 * @throws IllegalArgumentException if {@code ttl} is invalid (as {@link #setInBucketWithTTL}) or
	 *     any offset is null or outside {@code [0, 2^32-1]}
	 */
	public void replaceBitsWithTTL(String key, Collection<Long> offsets, Duration ttl) {
		requireValidTtl(ttl);
		requireValidOffsets(offsets);
		String script = """
				redis.call('DEL', KEYS[1])
				redis.call('SETBIT', KEYS[1], 0, 0)
				redis.call('PEXPIRE', KEYS[1], ARGV[1])
				for i = 2, #ARGV do
				  redis.call('SETBIT', KEYS[1], ARGV[i], 1)
				end
				return 1
				""";
		runScript(redissonClient.getScript(), script, RScript.ReturnType.LONG, List.of(key), Long.class, bitArgs(offsets, ttl));
	}

	/**
	 * {@link #replaceBitsWithTTL}, but only if the key doesn't exist, so a stale snapshot can't
	 * overwrite a bitmap a concurrent writer has built since. Sent once, so the answer is exact or
	 * the call throws.
	 *
	 * @return {@code true} if this call built the key
	 * @throws IllegalArgumentException as {@link #replaceBitsWithTTL}
	 */
	public boolean populateBitsIfAbsentWithTTL(String key, Collection<Long> offsets, Duration ttl) {
		requireValidTtl(ttl);
		requireValidOffsets(offsets);
		String script = """
				if redis.call('EXISTS', KEYS[1]) == 1 then
				  return 0
				end
				redis.call('SETBIT', KEYS[1], 0, 0)
				redis.call('PEXPIRE', KEYS[1], ARGV[1])
				for i = 2, #ARGV do
				  redis.call('SETBIT', KEYS[1], ARGV[i], 1)
				end
				return 1
				""";
		Long built = runScript(scriptOnce(), script, RScript.ReturnType.LONG, List.of(key), Long.class, bitArgs(offsets, ttl));
		return Long.valueOf(1L).equals(built);
	}

	/** Deletes the bitmap. */
	public void deleteBitSet(String key) {
		redissonClient.getBitSet(key).delete();
	}

	/** Batched {@link #deleteBitSet}. */
	public RedisCommand deleteBitSetAsync(String key) {
		return batch -> batch.getBitSet(key).deleteAsync();
	}

	// --- Scripts and batches ---

	/**
	 * Runs a Lua script atomically on the server in one round-trip, in {@link RScript.Mode#READ_WRITE}.
	 *
	 * <p>Sent once: if Redis doesn't answer in time the call throws, and the script may or may not
	 * have run. A retry could run a non-idempotent script twice.
	 *
	 * <p>Arguments go through the client's JSON codec. Numbers reach Lua as their digits; a
	 * {@code String} arrives JSON-encoded, quotes included, so pass numbers as numbers wherever a
	 * command expects an integer. {@link RScript.ReturnType#LONG} bypasses the codec on the way back;
	 * a table reply is decoded by the codec, so return numbers rather than bare strings.
	 *
	 * @param keys   the keys the script touches ({@code KEYS[1..N]})
	 * @param tClass the type to convert the reply to: {@code null} stays {@code null}, an instance of
	 *     {@code tClass} is cast, anything else goes through {@code DefaultObjectMapper}
	 * @param args   the script arguments ({@code ARGV[1..N]})
	 */
	public <T> T executeScript(String script, RScript.ReturnType returnType, List<String> keys, Class<T> tClass,
			Object... args) {
		return runScript(scriptOnce(), script, returnType, keys, tClass, args);
	}

	/**
	 * Sends the commands in one round-trip. Read a {@link RedisResult}'s reply after this returns.
	 *
	 * <p>A batch is pipelined, not transactional: if one command fails this throws, and the commands
	 * around it may still have applied. It is sent once: if Redis doesn't answer in time this throws,
	 * and any of its commands may have run.
	 */
	public void execute(List<RedisCommand> commands) {
		RBatch batch = redissonClient.createBatch(BatchOptions.defaults().retryAttempts(0));
		commands.forEach(command -> command.execute(batch));
		batch.execute();
	}

	// --- Helpers ---

	private <V> RBucket<V> bucketOnce(String key) {
		return redissonClient.getBucket(PlainOptions.name(key).retryAttempts(0));
	}

	private <V> RScoredSortedSet<V> sortedSetOnce(String key) {
		return redissonClient.getScoredSortedSet(PlainOptions.name(key).retryAttempts(0));
	}

	private <V> RSet<V> setOnce(String key) {
		return redissonClient.getSet(PlainOptions.name(key).retryAttempts(0));
	}

	private RScript scriptOnce() {
		return redissonClient.getScript(OptionalOptions.defaults().retryAttempts(0));
	}

	private <T> T runScript(RScript runner, String script, RScript.ReturnType returnType, List<String> keys,
			Class<T> tClass, Object... args) {
		return convert(runner.eval(RScript.Mode.READ_WRITE, script, returnType, new ArrayList<>(keys), args), tClass);
	}

	private <T> T convert(Object raw, Class<T> tClass) {
		if (raw == null) {
			return null;
		}
		return tClass.isInstance(raw) ? tClass.cast(raw) : objectMapper.convertValue(raw, tClass);
	}

	private <T> List<T> convertAll(Collection<?> raw, Class<T> tClass) {
		return raw.stream().map(value -> convert(value, tClass)).toList();
	}

	private <T> List<ScoredValue<T>> scored(Collection<? extends ScoredEntry<?>> entries, Class<T> tClass) {
		return entries.stream().map(entry -> new ScoredValue<>(convert(entry.getValue(), tClass), entry.getScore())).toList();
	}

	/** Splits an object's properties into fields to write and fields to remove (those that are null). */
	private FieldWrites fieldWrites(Object object) {
		Map<String, Object> all = allFieldsMapper.convertValue(object, new TypeReference<>() {});
		Map<String, Object> values = new LinkedHashMap<>();
		List<String> cleared = new ArrayList<>();
		MapUtils.emptyIfNull(all).forEach((field, value) -> {
			if (value == null) {
				cleared.add(field);
			} else {
				values.put(field, value);
			}
		});
		return new FieldWrites(values, cleared);
	}

	private void queueFieldWrites(RBatch batch, String key, FieldWrites writes) {
		if (!writes.values().isEmpty()) {
			batch.getMap(key).putAllAsync(writes.values());
		}
		if (!writes.cleared().isEmpty()) {
			batch.getMap(key).fastRemoveAsync(writes.cleared().toArray());
		}
	}

	/**
	 * One script for a hash write: {@code ARGV} is the TTL in millis (0 for none), the number of
	 * field/value pairs, the pairs, then the fields to remove. One {@code HSET} per field rather than
	 * one over {@code unpack(ARGV)}, which Lua caps at 8000 results. The {@code PEXPIRE} sits right
	 * after the first field creates the key, so even an unforeseen error leaves a key that expires.
	 * Field names and values go through the same codec encoder as {@code putAll}'s, so everything
	 * written here reads back through the other map methods. Idempotent, so it keeps the retry.
	 */
	private void writeFields(String key, FieldWrites writes, Duration ttl) {
		String script = """
				local ttl = tonumber(ARGV[1])
				local pairsEnd = 2 + 2 * tonumber(ARGV[2])
				for i = 3, pairsEnd, 2 do
				  redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1])
				  if i == 3 and ttl > 0 then
				    redis.call('PEXPIRE', KEYS[1], ttl)
				  end
				end
				for i = pairsEnd + 1, #ARGV do
				  redis.call('HDEL', KEYS[1], ARGV[i])
				end
				if pairsEnd == 2 and ttl > 0 then
				  redis.call('PEXPIRE', KEYS[1], ttl)
				end
				return 1
				""";
		List<Object> args = new ArrayList<>(2 + 2 * writes.values().size() + writes.cleared().size());
		args.add(ttl == null ? 0L : ttl.toMillis());
		args.add((long) writes.values().size());
		writes.values().forEach((field, value) -> {
			args.add(field);
			args.add(value);
		});
		args.addAll(writes.cleared());
		runScript(redissonClient.getScript(), script, RScript.ReturnType.LONG, List.of(key), Long.class, args.toArray());
	}

	/**
	 * Rejects a TTL Redis wouldn't treat as an expiry: under 1 ms, which {@code PEXPIRE} reads as
	 * "delete now" and a script would discard what it just wrote, or over a century, which Redis
	 * refuses only after a script's earlier writes have run.
	 */
	private void requireValidTtl(Duration ttl) {
		if (ttl != null && ttl.compareTo(MAX_TTL) > 0) {
			throw new IllegalArgumentException("ttl must be at most a century, was " + ttl
					+ ": Redis refuses it, and only after a script's earlier writes have run");
		}
		if (ttl == null || ttl.toMillis() <= 0) {
			throw new IllegalArgumentException("ttl must be at least 1 ms, was " + ttl
					+ ": PEXPIRE with it would delete the key instead of expiring it");
		}
	}

	private void requireValidPage(int offset, int count) {
		Preconditions.checkArgument(offset >= 0, "offset must not be negative, was %s", offset);
		Preconditions.checkArgument(count > 0, "count must be positive, was %s", count);
	}

	/** Rejects an offset Redis would refuse, before any command that can't be undone has run. */
	private void requireValidOffset(Long offset) {
		if (offset == null || offset < 0 || offset > MAX_BIT_OFFSET) {
			throw new IllegalArgumentException("bit offset " + offset + " is outside [0, " + MAX_BIT_OFFSET
					+ "]; Redis would refuse it. A bitmap is indexed by a dense, small id space, never by a user id");
		}
	}

	private void requireValidOffsets(Collection<Long> offsets) {
		if (CollectionUtils.isNotEmpty(offsets)) {
			offsets.forEach(this::requireValidOffset);
		}
	}

	/** {@code ARGV} for the bitmap build scripts: the TTL in millis, then every offset. */
	private Object[] bitArgs(Collection<Long> offsets, Duration ttl) {
		List<Object> args = new ArrayList<>(CollectionUtils.size(offsets) + 1);
		args.add(ttl.toMillis());
		if (CollectionUtils.isNotEmpty(offsets)) {
			args.addAll(offsets);
		}
		return args.toArray();
	}

	private record FieldWrites(Map<String, Object> values, List<String> cleared) {

		boolean isEmpty() {
			return values.isEmpty() && cleared.isEmpty();
		}
	}
}
