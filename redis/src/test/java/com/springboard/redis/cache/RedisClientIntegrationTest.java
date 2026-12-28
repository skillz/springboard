package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.TestRedis;
import org.redisson.client.codec.StringCodec;

/**
 * Covers {@link RedisClient#removeFromMap}, {@link RedisClient#putAllInMapWithTTL},
 * {@link RedisClient#getAndDeleteFromBucket}, the bitmap methods and the TTL guard shared by every
 * {@code *WithTTL} method against a real Redis.
 *
 * <p>The bitmap and consume-once cases are here rather than in a unit test because every way they
 * can fail is silent: a rebuild that forgets its TTL leaves an immortal key, a guard that misreads
 * existence turns into a lost write, and an offset passed in the wrong wire form makes Redis reject
 * a command nobody is checking the reply of. None of that is observable against a mock.
 *
 * <p>The removeFromMap pair matters more than it looks:
 * {@code removeFromMap} exists so one entry can be dropped from a hash that holds several
 * independent entries per key, and the failure it has to rule out is silent — a field-name encoding
 * mismatch between the write and the remove would make the HDEL a no-op with no error anywhere.
 * Asserting that the *sibling* field survives is what makes that visible.
 *
 * <p>The putAllInMapWithTTL cases guard the same seam from the other side: the scripted write hands
 * field names and values to Redis as script arguments, not as hash fields, so one of them reads two
 * keys back raw through a {@code StringCodec} map and compares bytes with a plain {@code putInMap}. A
 * drift between the two encoding paths shows up there as different bytes, rather than as an HGET that
 * silently misses.
 *
 * <p>Runs against Redis in Docker ({@link TestRedis}); skipped where Docker is absent.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisClientIntegrationTest {

    private static final String KEY = "Data:redisclient-it";
    private static final String BUCKET_KEY = "Data:redisclient-it-bucket";
    private static final String MAP_TTL_KEY = "Data:redisclient-it-map-ttl";
    private static final String MAP_TWIN_KEY = "Data:redisclient-it-map-twin";
    private static final String BITS_KEY = "Data:redisclient-it-bits";
    private static final String COUNTER_KEY = "Data:redisclient-it-counter";

    private RedissonClient redissonClient;
    private RedisClient redisClient;

    @BeforeAll
    void connect() {
        redissonClient = RedissonClientBuilder.builder()
                .uri(TestRedis.url())
                .applicationName("redis-client-test")
                .build();
        redisClient = new RedisClient(redissonClient);
    }

    @AfterAll
    void disconnect() {
        if (redissonClient != null) {
            redissonClient.shutdown();
        }
    }

    @Test
    void removeFromMap_dropsOnlyTheNamedFields() {
        redisClient.deleteMap(KEY);
        redisClient.putInMap(KEY, "keep", "kept-value");
        redisClient.putInMap(KEY, "drop", "dropped-value");

        redisClient.removeFromMap(KEY, "drop");

        // The field written by putInMap must be the field removeFromMap addresses. If the two
        // encoded the field name differently the HDEL would silently no-op and both would survive.
        assertThat(redisClient.existsHashInMap(KEY, "drop")).isFalse();
        assertThat(redisClient.existsHashInMap(KEY, "keep")).isTrue();
        assertThat(redisClient.getValueFromMap(KEY, "keep", String.class)).contains("kept-value");

        redisClient.deleteMap(KEY);
    }

    @Test
    void removeFromMap_removesSeveralFieldsAtOnce() {
        redisClient.deleteMap(KEY);
        redisClient.putInMap(KEY, "a", "1");
        redisClient.putInMap(KEY, "b", "2");
        redisClient.putInMap(KEY, "c", "3");

        redisClient.removeFromMap(KEY, "a", "c");

        assertThat(redisClient.existsHashInMap(KEY, "a")).isFalse();
        assertThat(redisClient.existsHashInMap(KEY, "b")).isTrue();
        assertThat(redisClient.existsHashInMap(KEY, "c")).isFalse();

        redisClient.deleteMap(KEY);
    }

    /** A missing key and a missing field are both documented as no-ops — not errors. */
    @Test
    void removeFromMap_isANoOpForAMissingKeyOrField() {
        redisClient.deleteMap(KEY);
        redisClient.removeFromMap(KEY, "never-existed");

        redisClient.putInMap(KEY, "present", "v");
        redisClient.removeFromMap(KEY, "also-never-existed");
        assertThat(redisClient.existsHashInMap(KEY, "present")).isTrue();

        redisClient.deleteMap(KEY);
    }

    @Test
    void removeFromMapAsync_removesWhenTheBatchExecutes() {
        redisClient.deleteMap(KEY);
        redisClient.putInMap(KEY, "keep", "kept-value");
        redisClient.putInMap(KEY, "drop", "dropped-value");

        redisClient.execute(List.of(redisClient.removeFromMapAsync(KEY, "drop")));

        assertThat(redisClient.existsHashInMap(KEY, "drop")).isFalse();
        assertThat(redisClient.existsHashInMap(KEY, "keep")).isTrue();

        redisClient.deleteMap(KEY);
    }

    /** The record a service would cache: one field per Jackson shape the map readers have to decode. */
    private record Profile(String name, Long count, Boolean active, List<String> tags) {}

    @Test
    void putAllInMapWithTTL_writesEveryFieldReadableByTheMapReaders() {
        redisClient.deleteMap(MAP_TTL_KEY);
        Profile profile = new Profile("ada", 10_000_000_042L, true, List.of("x", "y"));

        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, profile, Duration.ofSeconds(60L));

        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "name", String.class)).contains("ada");
        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "count", Long.class)).contains(10_000_000_042L);
        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "active", Boolean.class)).contains(true);
        assertThat(redisClient.getAllFromMap(MAP_TTL_KEY, Profile.class)).contains(profile);
        assertThat(redisClient.getAllFromMap(MAP_TTL_KEY, Profile.class, List.of("name", "count")))
                .contains(new Profile("ada", 10_000_000_042L, null, null));
        assertThat(redisClient.existsHashInMap(MAP_TTL_KEY, "tags")).isTrue();

        redisClient.deleteMap(MAP_TTL_KEY);
    }

    /** A TTL set by a separate call is the immortal-key bug this method exists to remove. */
    @Test
    void putAllInMapWithTTL_pinsTheTtlInTheSameStep() {
        redisClient.deleteMap(MAP_TTL_KEY);

        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of("a", 1), Duration.ofSeconds(60L));

        assertThat(redissonClient.getMap(MAP_TTL_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteMap(MAP_TTL_KEY);
    }

    /**
     * The scripted write hands field names and values to Redis as script arguments, which the codec
     * encodes on a different path from a hash field. Read both keys raw, through a StringCodec map that
     * bypasses the JSON codec, so a drift between the two paths is a visible byte difference here.
     */
    @Test
    void putAllInMapWithTTL_writesTheSameBytesAsPutAllInMap() {
        redisClient.deleteMap(MAP_TTL_KEY);
        redisClient.deleteMap(MAP_TWIN_KEY);
        Profile profile = new Profile("ada", 10_000_000_042L, true, List.of("x", "y"));

        redisClient.putAllInMap(MAP_TWIN_KEY, profile);
        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, profile, Duration.ofSeconds(60L));

        Map<String, String> viaPutAll = redissonClient.<String, String>getMap(MAP_TWIN_KEY, StringCodec.INSTANCE).readAllMap();
        Map<String, String> viaScript = redissonClient.<String, String>getMap(MAP_TTL_KEY, StringCodec.INSTANCE).readAllMap();
        assertThat(viaScript).hasSize(4).isEqualTo(viaPutAll);
        // The wire form itself, so a codec change is a deliberate one: the JSON codec quotes field names too.
        assertThat(viaScript).containsEntry("\"name\"", "\"ada\"").containsEntry("\"count\"", "10000000042");

        redisClient.deleteMap(MAP_TTL_KEY);
        redisClient.deleteMap(MAP_TWIN_KEY);
    }

    /** A field the script wrote must be one removeFromMap can address — the encodings have to match. */
    @Test
    void putAllInMapWithTTL_writesFieldsRemoveFromMapCanDrop() {
        redisClient.deleteMap(MAP_TTL_KEY);
        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of("keep", "kept-value", "drop", "dropped-value"), Duration.ofSeconds(60L));

        redisClient.removeFromMap(MAP_TTL_KEY, "drop");

        assertThat(redisClient.existsHashInMap(MAP_TTL_KEY, "drop")).isFalse();
        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "keep", String.class)).contains("kept-value");

        redisClient.deleteMap(MAP_TTL_KEY);
    }

    /** Fields merge into an existing hash, as putAll always did, and the TTL is re-pinned on every write. */
    @Test
    void putAllInMapWithTTL_mergesIntoAnExistingHashAndRepinsItsTtl() {
        redisClient.deleteMap(MAP_TTL_KEY);
        redisClient.putInMap(MAP_TTL_KEY, "keep", "kept-value");
        assertThat(redissonClient.getMap(MAP_TTL_KEY).remainTimeToLive()).isEqualTo(-1L);

        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of("added", "added-value"), Duration.ofSeconds(60L));

        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "keep", String.class)).contains("kept-value");
        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "added", String.class)).contains("added-value");
        assertThat(redissonClient.getMap(MAP_TTL_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteMap(MAP_TTL_KEY);
    }

    /** A hash cannot be empty, so an object with no fields has nothing to write and nothing to expire. */
    @Test
    void putAllInMapWithTTL_writesNothingForAnObjectWithNoFields() {
        redisClient.deleteMap(MAP_TTL_KEY);

        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of(), Duration.ofSeconds(60L));

        assertThat(redisClient.existsInMap(MAP_TTL_KEY)).isFalse();
    }

    /** A null value clears its field, so a property set back to null doesn't leave the old value. */
    @Test
    void putAllInMapWithTTL_aNullValueRemovesItsField() {
        redisClient.deleteMap(MAP_TTL_KEY);
        redisClient.putAllInMap(MAP_TTL_KEY, Map.of("present", "old", "missing", "old"));
        Map<String, Object> withNull = new HashMap<>();
        withNull.put("present", "v");
        withNull.put("missing", null);

        redisClient.putAllInMapWithTTL(MAP_TTL_KEY, withNull, Duration.ofSeconds(60L));

        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "present", String.class)).contains("v");
        assertThat(redisClient.existsHashInMap(MAP_TTL_KEY, "missing")).isFalse();
        assertThat(redissonClient.getMap(MAP_TTL_KEY).remainTimeToLive()).isGreaterThan(0L);
        redisClient.deleteMap(MAP_TTL_KEY);
    }

    /**
     * Same guard as the bitmap builders, for the same reason: {@code PEXPIRE key 0} deletes, so without
     * it the call would write the hash and immediately discard it, reporting success. Refused in Java,
     * before any Redis call — the existing hash is left exactly as it was, TTL-less included.
     */
    @Test
    void putAllInMapWithTTL_refusesATtlOfZeroWithoutTouchingTheExistingHash() {
        redisClient.deleteMap(MAP_TTL_KEY);
        redisClient.putInMap(MAP_TTL_KEY, "keep", "kept-value");

        assertThatThrownBy(() -> redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of("added", "v"), Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at least 1 ms");

        assertThat(redisClient.existsHashInMap(MAP_TTL_KEY, "added")).isFalse();
        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "keep", String.class)).contains("kept-value");
        assertThat(redissonClient.getMap(MAP_TTL_KEY).remainTimeToLive()).isEqualTo(-1L);

        redisClient.deleteMap(MAP_TTL_KEY);
    }

    @Test
    void putAllInMapWithTTL_refusesANegativeTtl() {
        redisClient.deleteMap(MAP_TTL_KEY);

        assertThatThrownBy(() -> redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of("a", 1), Duration.ofSeconds(-1L)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(redisClient.existsInMap(MAP_TTL_KEY)).isFalse();
    }

    /** The overflow twin: on a fresh key the PEXPIRE would fail after the first HSET, leaving it immortal. */
    @Test
    void putAllInMapWithTTL_refusesATtlRedisCannotExpire() {
        redisClient.deleteMap(MAP_TTL_KEY);

        assertThatThrownBy(() -> redisClient.putAllInMapWithTTL(MAP_TTL_KEY, Map.of("a", 1), Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at most");

        assertThat(redisClient.existsInMap(MAP_TTL_KEY)).isFalse();
    }

    /** The batched variant builds its command eagerly, so a bad TTL fails before any batch is assembled. */
    @Test
    void putAllInMapWithTTLAsync_refusesATtlOfZeroWhenTheCommandIsBuilt() {
        assertThatThrownBy(() -> redisClient.putAllInMapWithTTLAsync(MAP_TTL_KEY, Map.of("a", 1), Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void putAllInMapWithTTLAsync_writesAndExpiresWhenTheBatchExecutes() {
        redisClient.deleteMap(MAP_TTL_KEY);

        redisClient.execute(List.of(redisClient.putAllInMapWithTTLAsync(MAP_TTL_KEY, Map.of("a", 1), Duration.ofSeconds(60L))));

        assertThat(redisClient.getValueFromMap(MAP_TTL_KEY, "a", Integer.class)).contains(1);
        assertThat(redissonClient.getMap(MAP_TTL_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteMap(MAP_TTL_KEY);
    }

    /**
     * incrementCounterWithTTL is the template the bitmap builders copied, and it has the same two
     * silent failures: a zero TTL would PEXPIRE-delete the counter right after the INCR, so every call
     * returns 1 and the window never counts; an overflowing TTL would fail the PEXPIRE after the INCR
     * landed, leaving an immortal counter. Both are refused before any Redis call — no key appears.
     */
    @Test
    void incrementCounterWithTTL_refusesATtlOfZeroWithoutIncrementing() {
        redissonClient.getAtomicLong(COUNTER_KEY).delete();

        assertThatThrownBy(() -> redisClient.incrementCounterWithTTL(COUNTER_KEY, Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at least 1 ms");

        assertThat(redissonClient.getAtomicLong(COUNTER_KEY).isExists()).isFalse();
    }

    @Test
    void incrementCounterWithTTL_refusesATtlRedisCannotExpireWithoutIncrementing() {
        redissonClient.getAtomicLong(COUNTER_KEY).delete();

        assertThatThrownBy(() -> redisClient.incrementCounterWithTTL(COUNTER_KEY, Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at most");

        assertThat(redissonClient.getAtomicLong(COUNTER_KEY).isExists()).isFalse();
    }

    /** The fixed-window primitive itself: counts up, and the window is pinned by the first increment. */
    @Test
    void incrementCounterWithTTL_countsAndPinsTheTtlOnTheFirstIncrement() {
        redissonClient.getAtomicLong(COUNTER_KEY).delete();

        assertThat(redisClient.incrementCounterWithTTL(COUNTER_KEY, Duration.ofSeconds(60L))).isEqualTo(1L);
        assertThat(redisClient.incrementCounterWithTTL(COUNTER_KEY, Duration.ofSeconds(60L))).isEqualTo(2L);
        assertThat(redissonClient.getAtomicLong(COUNTER_KEY).remainTimeToLive()).isGreaterThan(0L);

        redissonClient.getAtomicLong(COUNTER_KEY).delete();
    }

    /** The batched variant builds its command eagerly, so a bad TTL fails before any batch is assembled. */
    @Test
    void incrementCounterWithTTLAsync_refusesATtlOfZeroWhenTheCommandIsBuilt() {
        assertThatThrownBy(() -> redisClient.incrementCounterWithTTLAsync(COUNTER_KEY, Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void incrementCounterWithTTLAsync_incrementsAndExpiresWhenTheBatchExecutes() {
        redissonClient.getAtomicLong(COUNTER_KEY).delete();

        redisClient.execute(List.of(redisClient.incrementCounterWithTTLAsync(COUNTER_KEY, Duration.ofSeconds(60L))));

        assertThat(redissonClient.getAtomicLong(COUNTER_KEY).get()).isEqualTo(1L);
        assertThat(redissonClient.getAtomicLong(COUNTER_KEY).remainTimeToLive()).isGreaterThan(0L);

        redissonClient.getAtomicLong(COUNTER_KEY).delete();
    }

    /**
     * SET ... PX is one command, so Redis would refuse these itself and write nothing; the guard makes
     * the refusal the same IllegalArgumentException every *WithTTL method throws, before the round-trip.
     */
    @Test
    void setInBucketWithTTL_refusesABadTtlBeforeAnyRedisCall() {
        redisClient.deleteBucket(BUCKET_KEY);

        assertThatThrownBy(() -> redisClient.setInBucketWithTTL(BUCKET_KEY, "v", Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at least 1 ms");
        assertThatThrownBy(() -> redisClient.setInBucketWithTTL(BUCKET_KEY, "v", Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at most");

        assertThat(redisClient.existsInBucket(BUCKET_KEY)).isFalse();
    }

    @Test
    void setInBucketWithTTL_writesTheValueWithItsTtl() {
        redisClient.deleteBucket(BUCKET_KEY);

        redisClient.setInBucketWithTTL(BUCKET_KEY, "v", Duration.ofSeconds(60L));

        assertThat(redisClient.getFromBucket(BUCKET_KEY, String.class)).contains("v");
        assertThat(redissonClient.getBucket(BUCKET_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteBucket(BUCKET_KEY);
    }

    @Test
    void setInBucketWithTTLAsync_refusesATtlOfZeroWhenTheCommandIsBuilt() {
        assertThatThrownBy(() -> redisClient.setInBucketWithTTLAsync(BUCKET_KEY, "v", Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * The consume-once guarantee, which is the only reason this method exists over get-then-delete.
     */
    @Test
    void getAndDeleteFromBucket_returnsTheValueOnceAndLeavesNothing() {
        redisClient.deleteBucket(BUCKET_KEY);
        redisClient.setInBucket(BUCKET_KEY, 10000000042L);

        assertThat(redisClient.getAndDeleteFromBucket(BUCKET_KEY, Long.class)).contains(10000000042L);
        assertThat(redisClient.getAndDeleteFromBucket(BUCKET_KEY, Long.class)).isEmpty();
        assertThat(redisClient.existsInBucket(BUCKET_KEY)).isFalse();
    }

    @Test
    void getAndDeleteFromBucket_isEmptyForAMissingKey() {
        redisClient.deleteBucket(BUCKET_KEY);

        assertThat(redisClient.getAndDeleteFromBucket(BUCKET_KEY, Long.class)).isEmpty();
    }

    @Test
    void getBits_readsEveryOffsetInTheOrderAsked() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L, 7L), Duration.ofSeconds(60L));

        // Order matters: the caller zips this back against its own list of offsets.
        assertThat(redisClient.getBits(BITS_KEY, List.of(7L, 2L, 1L)))
                .containsExactly(true, false, true);

        redisClient.deleteBitSet(BITS_KEY);
    }

    @Test
    void getBits_answersAnEmptyListWithoutTouchingRedis() {
        assertThat(redisClient.getBits("Data:redisclient-it-never-created", List.of())).isEmpty();
    }

    /**
     * The whole point of the scripted rebuild: an empty set still creates the key, so a caller can
     * tell "built, and empty" from "never built". A plain bitmap cannot express that, because Redis
     * reads a missing key as all zeroes.
     */
    @Test
    void replaceBitsWithTTL_createsTheKeyEvenWithNoOffsets() {
        redisClient.deleteBitSet(BITS_KEY);

        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(), Duration.ofSeconds(60L));

        assertThat(redissonClient.getBitSet(BITS_KEY).isExists()).isTrue();
        assertThat(redisClient.getBit(BITS_KEY, 0L)).isFalse();

        redisClient.deleteBitSet(BITS_KEY);
    }

    @Test
    void setBitIfExists_reportsWhetherTheWriteLanded() {
        redisClient.deleteBitSet(BITS_KEY);

        assertThat(redisClient.setBitIfExists(BITS_KEY, 5L, true)).isFalse();
        assertThat(redissonClient.getBitSet(BITS_KEY).isExists()).isFalse();

        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(), Duration.ofSeconds(60L));
        assertThat(redisClient.setBitIfExists(BITS_KEY, 5L, true)).isTrue();
        assertThat(redisClient.getBit(BITS_KEY, 5L)).isTrue();

        redisClient.deleteBitSet(BITS_KEY);
    }

    @Test
    void populateBitsIfAbsentWithTTL_buildsAMissingKeyWithItsTtl() {
        redisClient.deleteBitSet(BITS_KEY);

        assertThat(redisClient.populateBitsIfAbsentWithTTL(BITS_KEY, List.of(3L), Duration.ofSeconds(60L))).isTrue();

        assertThat(redisClient.getBits(BITS_KEY, List.of(0L, 3L))).containsExactly(false, true);
        assertThat(redissonClient.getBitSet(BITS_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteBitSet(BITS_KEY);
    }

    /** The stale-snapshot guard: a rebuild must never overwrite a bitmap someone else already built. */
    @Test
    void populateBitsIfAbsentWithTTL_leavesAnExistingBitmapAlone() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(7L), Duration.ofSeconds(60L));

        assertThat(redisClient.populateBitsIfAbsentWithTTL(BITS_KEY, List.of(3L), Duration.ofSeconds(60L))).isFalse();

        assertThat(redisClient.getBits(BITS_KEY, List.of(3L, 7L))).containsExactly(false, true);

        redisClient.deleteBitSet(BITS_KEY);
    }

    /** A TTL set by a separate call is the immortal-key bug this method exists to remove. */
    @Test
    void replaceBitsWithTTL_pinsTheTtlInTheSameStep() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(3L), Duration.ofSeconds(60L));

        assertThat(redissonClient.getBitSet(BITS_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteBitSet(BITS_KEY);
    }

    /**
     * A zero TTL reaches Redis as {@code PEXPIRE key 0}, which DELETES rather than persists — so
     * without this guard the call would build the bitmap and immediately discard it, reporting
     * success. Caught in Java so a misconfigured duration is a loud failure, not a cache that
     * silently never holds anything.
     */
    @Test
    void replaceBitsWithTTL_refusesATtlOfZero() {
        assertThatThrownBy(() -> redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L), Duration.ofSeconds(0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at least 1 ms");

        assertThat(redissonClient.getBitSet(BITS_KEY).isExists()).isFalse();
    }

    @Test
    void replaceBitsWithTTL_refusesANegativeTtl() {
        assertThatThrownBy(() -> redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L), Duration.ofSeconds(-1L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * The overflowing TTL is the dangerous twin of the zero one. A "never expire" sentinel such as
     * {@code Duration.ofSeconds(Long.MAX_VALUE)} is positive, and Redis rejects that {@code PEXPIRE} only once the
     * script has already run its {@code DEL} and first {@code SETBIT} — the old bitmap gone, the key
     * that remains immortal. As with the offset test, this asserts the aftermath: the guard runs before
     * any Redis call, so the existing bitmap and its TTL survive.
     */
    @Test
    void replaceBitsWithTTL_refusesATtlRedisCannotExpireWithoutTouchingTheExistingBitmap() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L, 2L), Duration.ofSeconds(60L));

        assertThatThrownBy(() -> redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L), Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at most");

        assertThat(redisClient.getBits(BITS_KEY, List.of(1L, 2L))).containsExactly(true, true);
        assertThat(redissonClient.getBitSet(BITS_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteBitSet(BITS_KEY);
    }

    /**
     * For the if-absent builder the same overflow is worse: a half-built key would EXIST, so every
     * later populate would return false and the cache would stay cold until someone deleted the key
     * by hand. The guard must leave no key behind.
     */
    @Test
    void populateBitsIfAbsentWithTTL_refusesATtlRedisCannotExpireWithoutCreatingTheKey() {
        redisClient.deleteBitSet(BITS_KEY);

        assertThatThrownBy(() -> redisClient.populateBitsIfAbsentWithTTL(BITS_KEY, List.of(1L), Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl must be at most");

        assertThat(redissonClient.getBitSet(BITS_KEY).isExists()).isFalse();
    }

    /** The cap is a century, which Redis accepts; anything a real cache asks for sits far below it. */
    @Test
    void replaceBitsWithTTL_acceptsATtlOfACentury() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L), Duration.ofDays(365L * 100));

        assertThat(redissonClient.getBitSet(BITS_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteBitSet(BITS_KEY);
    }

    /**
     * The offset Redis refuses must be refused BEFORE the script runs: its first statement is a DEL,
     * and Redis Lua does not roll back, so an error inside the loop would leave the previous bitmap
     * destroyed. This asserts the aftermath, not just the throw — the old bitmap and its TTL survive.
     */
    @Test
    void replaceBitsWithTTL_rejectsAnOutOfRangeOffsetWithoutTouchingTheExistingBitmap() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L, 2L), Duration.ofSeconds(60L));

        // Larger than 2^32-1 — and smaller than any end-user id this estate issues.
        assertThatThrownBy(() -> redisClient.replaceBitsWithTTL(BITS_KEY, List.of(10_000_000_001L), Duration.ofSeconds(60L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside [0, 4294967295]");

        assertThat(redisClient.getBits(BITS_KEY, List.of(1L, 2L))).containsExactly(true, true);
        assertThat(redissonClient.getBitSet(BITS_KEY).remainTimeToLive()).isGreaterThan(0L);

        redisClient.deleteBitSet(BITS_KEY);
    }

    @Test
    void replaceBitsWithTTL_rejectsANegativeOffset() {
        assertThatThrownBy(() -> redisClient.replaceBitsWithTTL(BITS_KEY, List.of(-1L), Duration.ofSeconds(60L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Belt and braces for an error no validation anticipated: PEXPIRE is issued before the loop, so
     * a key that exists after a rebuild always carries a TTL rather than living forever.
     */
    @Test
    void replaceBitsWithTTL_pinsTheTtlBeforeWritingAnyOffset() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L, 2L, 3L), Duration.ofSeconds(60L));

        assertThat(redissonClient.getBitSet(BITS_KEY).remainTimeToLive()).isGreaterThan(0L);
        assertThat(redisClient.getBits(BITS_KEY, List.of(1L, 2L, 3L))).containsExactly(true, true, true);

        redisClient.deleteBitSet(BITS_KEY);
    }

    @Test
    void setBit_andSetBitIfExists_rejectAnOutOfRangeOffset() {
        assertThatThrownBy(() -> redisClient.setBit(BITS_KEY, 10_000_000_001L, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> redisClient.setBitIfExists(BITS_KEY, 10_000_000_001L, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void replaceBitsWithTTL_dropsBitsThatWereSetBefore() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(1L, 2L, 3L), Duration.ofSeconds(60L));
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(3L), Duration.ofSeconds(60L));

        assertThat(redisClient.getBits(BITS_KEY, List.of(1L, 2L, 3L)))
                .containsExactly(false, false, true);

        redisClient.deleteBitSet(BITS_KEY);
    }

    @Test
    void setBitIfExists_writesOnAPopulatedBitmap() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(), Duration.ofSeconds(60L));

        redisClient.setBitIfExists(BITS_KEY, 5L, true);

        assertThat(redisClient.getBit(BITS_KEY, 5L)).isTrue();

        redisClient.deleteBitSet(BITS_KEY);
    }

    /**
     * The guard that stops a bit-flip resurrecting a key that was never built — such a bitmap would
     * look authoritative while holding exactly one of the caller's entries.
     */
    @Test
    void setBitIfExists_isANoOpOnAColdKey() {
        redisClient.deleteBitSet(BITS_KEY);

        redisClient.setBitIfExists(BITS_KEY, 5L, true);

        assertThat(redissonClient.getBitSet(BITS_KEY).isExists()).isFalse();
    }

    @Test
    void setBitIfExists_clearsABitWithoutDeletingTheKey() {
        redisClient.replaceBitsWithTTL(BITS_KEY, List.of(5L), Duration.ofSeconds(60L));

        redisClient.setBitIfExists(BITS_KEY, 5L, false);

        assertThat(redisClient.getBit(BITS_KEY, 5L)).isFalse();
        // Clearing the last bit must not make the bitmap look un-built.
        assertThat(redissonClient.getBitSet(BITS_KEY).isExists()).isTrue();

        redisClient.deleteBitSet(BITS_KEY);
    }
}
