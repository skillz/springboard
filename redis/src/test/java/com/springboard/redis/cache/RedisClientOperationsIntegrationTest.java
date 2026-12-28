package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.TestRedis;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The {@link RedisClient} operations {@link RedisClientIntegrationTest} doesn't reach: buckets and
 * maps holding a DTO (the codec round-trip), the batched variants, sorted sets, plain counters and
 * {@link RedisClient#executeScript} conversions. Runs against Redis in Docker ({@link TestRedis}).
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisClientOperationsIntegrationTest {

	private static final String PREFIX = "Data:redisclient-ops-it:";

	private RedissonClient redissonClient;
	private RedisClient redisClient;

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	static class Profile {
		private Long id;
		private String name;
		private BigDecimal balance;
		private Instant joinedAt;
	}

	private final Profile profile = new Profile(42L, "Ada", new BigDecimal("12.50"),
			Instant.parse("2026-12-27T10:15:30.123Z"));

	@BeforeAll
	void connect() {
		redissonClient = TestRedis.newClient("redis-client-ops-test");
		redisClient = new RedisClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		redissonClient.shutdown();
	}

	private String key(String name) {
		return PREFIX + name;
	}

	@Test
	void bucket_roundTripsADto_withDecimalsAndInstants() {
		String key = key("bucket-dto");

		redisClient.setInBucket(key, profile);

		assertThat(redisClient.existsInBucket(key)).isTrue();
		assertThat(redisClient.getFromBucket(key, Profile.class)).contains(profile);
		redisClient.deleteBucket(key);
		assertThat(redisClient.getFromBucket(key, Profile.class)).isEmpty();
	}

	@Test
	void decimals_keepEveryDigitAndTheirScale() {
		BigDecimal money = new BigDecimal("123456789012345678.90");
		String bucket = key("decimal-bucket");
		String map = key("decimal-map");
		String hash = key("decimal-hash");

		redisClient.setInBucket(bucket, money);
		redisClient.putInMap(map, "amount", money);
		redisClient.putAllInMap(hash, new Profile(1L, "big", money, null));

		assertThat(redisClient.getFromBucket(bucket, BigDecimal.class)).contains(money);
		assertThat(redisClient.getValueFromMap(map, "amount", BigDecimal.class)).contains(money);
		assertThat(redisClient.getAllFromMap(hash, Profile.class)).get()
				.extracting(Profile::getBalance).isEqualTo(money);
	}

	@Test
	void bucketWithTtl_expires() {
		String key = key("bucket-ttl");

		redisClient.setInBucketWithTTL(key, "short-lived", Duration.ofMillis(200L));

		assertThat(redisClient.getFromBucket(key, String.class)).contains("short-lived");
		assertThat(redissonClient.getBucket(key).remainTimeToLive()).isBetween(1L, 200L);
	}

	@Test
	void batchedBucketWithTtl_expires_andSetBitWritesTheBit() {
		String bucket = key("batch-bucket-ttl");
		String bits = key("set-bit");
		redisClient.deleteBitSet(bits);

		redisClient.execute(List.of(redisClient.setInBucketWithTTLAsync(bucket, "batched", Duration.ofSeconds(5L))));
		redisClient.setBit(bits, 7L, true);

		assertThat(redisClient.getFromBucket(bucket, String.class)).contains("batched");
		assertThat(redissonClient.getBucket(bucket).remainTimeToLive()).isBetween(1L, 5_000L);
		assertThat(redisClient.getBit(bits, 7L)).isTrue();
		assertThat(redisClient.getBit(bits, 6L)).isFalse();
	}

	@Test
	void getValueFromMap_missingField_isEmpty() {
		String key = key("map-missing-field");
		redisClient.putInMap(key, "present", "yes");

		assertThat(redisClient.getValueFromMap(key, "absent", String.class)).isEmpty();
	}

	@Test
	void batchedBucketAndMapCommands_landInOneExecute() {
		String bucket = key("batch-bucket");
		String map = key("batch-map");
		String gone = key("batch-gone");
		redisClient.setInBucket(gone, "to delete");
		redisClient.putInMap(key("batch-map-gone"), "f", "v");

		redisClient.execute(List.of(
				redisClient.setInBucketAsync(bucket, profile),
				redisClient.putInMapAsync(map, "name", "Ada"),
				redisClient.putAllInMapAsync(map, Map.of("city", "Pune", "age", 36)),
				redisClient.deleteBucketAsync(gone),
				redisClient.deleteMapAsync(key("batch-map-gone"))));

		assertThat(redisClient.getFromBucket(bucket, Profile.class)).contains(profile);
		assertThat(redisClient.getValueFromMap(map, "name", String.class)).contains("Ada");
		assertThat(redisClient.getValueFromMap(map, "age", Integer.class)).contains(36);
		assertThat(redisClient.existsInBucket(gone)).isFalse();
		assertThat(redisClient.existsInMap(key("batch-map-gone"))).isFalse();
	}

	@Test
	void map_roundTripsADto_andReadsAProjectedSlice() {
		String key = key("map-dto");

		redisClient.putAllInMap(key, profile);

		assertThat(redisClient.getAllFromMap(key, Profile.class)).contains(profile);
		assertThat(redisClient.getAllFromMap(key, Profile.class, List.of("id", "name")))
				.contains(new Profile(42L, "Ada", null, null));
		assertThat(redisClient.getAllFromMap(key("map-missing"), Profile.class)).isEmpty();
		assertThat(redisClient.getValueFromMap(key, "", String.class)).isEmpty();
	}

	@Test
	void sortedSet_readsInScoreOrder_bothWays() {
		String key = key("zset");
		redisClient.deleteSortedSet(key);
		Map<Object, Double> scores = new LinkedHashMap<>();
		scores.put("b", 2.0);
		scores.put("c", 3.0);

		redisClient.addToSortedSetWithScore(key, "a", 1.0);
		redisClient.addAllToSortedSet(key, scores);
		redisClient.execute(List.of(redisClient.addToSortedSetWithScoreAsync(key, "d", 4.0)));

		assertThat(redisClient.getAllFromSortedSetAscending(key, String.class)).containsExactly("a", "b", "c", "d");
		assertThat(redisClient.getAllFromSortedSetDescending(key, String.class)).containsExactly("d", "c", "b", "a");
		assertThat(redisClient.getAllFromSortedSetAscending(key("zset-missing"), String.class)).isEmpty();
	}

	@Test
	void sortedSet_withoutScore_ordersByInsertionTime() throws InterruptedException {
		String key = key("zset-now");
		redisClient.deleteSortedSet(key);

		redisClient.addToSortedSet(key, "first");
		Thread.sleep(5);
		redisClient.execute(List.of(redisClient.addToSortedSetAsync(key, "second")));
		Thread.sleep(5);
		redisClient.execute(List.of(redisClient.addAllToSortedSetAsync(key, Map.of("third", (double) System.currentTimeMillis()))));

		assertThat(redisClient.getAllFromSortedSetAscending(key, String.class)).containsExactly("first", "second", "third");
		redisClient.execute(List.of(redisClient.deleteSortedSetAsync(key)));
		assertThat(redisClient.getAllFromSortedSetAscending(key, String.class)).isEmpty();
	}

	@Test
	void counter_incrementsAtomically() {
		String key = key("counter");
		redissonClient.getAtomicLong(key).delete();

		assertThat(redisClient.incrementCounter(key)).isEqualTo(1L);
		assertThat(redisClient.incrementCounter(key)).isEqualTo(2L);
		assertThat(redissonClient.getAtomicLong(key).remainTimeToLive()).as("no expiry").isEqualTo(-1L);
	}

	@Test
	void executeScript_convertsTheReply_andKeepsNil() {
		Long asLong = redisClient.executeScript("return tonumber(ARGV[1]) * 2", RScript.ReturnType.LONG,
				List.of(key("script")), Long.class, 21L);
		Integer asInteger = redisClient.executeScript("return 7", RScript.ReturnType.LONG,
				List.of(key("script")), Integer.class);
		Object nil = redisClient.executeScript("return redis.call('GET', KEYS[1])", RScript.ReturnType.VALUE,
				List.of(key("script-missing")), String.class);

		assertThat(asLong).isEqualTo(42L);
		assertThat(asInteger).isEqualTo(7);
		assertThat(nil).isNull();
	}

	@Test
	void instants_keepMillisecondPrecision() {
		String key = key("instant");
		Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

		redisClient.setInBucket(key, now);

		assertThat(redisClient.getFromBucket(key, Instant.class)).contains(now);
	}
}
