package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.TestRedis;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The sorted-set, set, bucket, key, map and counter operations added to {@link RedisClient}, and the
 * fixes to its existing ones, against Redis in Docker ({@link TestRedis}). Each test uses keys named
 * after itself.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisClientApiIntegrationTest {

	private RedissonClient redissonClient;
	private RedisClient redis;
	private String prefix;

	record Player(String id, long points) {
	}

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	static class Account {
		private String id;
		private String nickname;
		private Long balance;
	}

	@BeforeAll
	void connect() {
		redissonClient = TestRedis.newClient("redis-client-api-test");
		redis = new RedisClient(redissonClient);
	}

	@AfterAll
	void disconnect() {
		redissonClient.shutdown();
	}

	@BeforeEach
	void keysFor(TestInfo test) {
		prefix = "Data:api-it:" + test.getTestMethod().orElseThrow().getName() + ":";
		redissonClient.getKeys().deleteByPattern(prefix + "*");
	}

	private String key(String name) {
		return prefix + name;
	}

	private String leaderboard() {
		String key = key("board");
		redis.addAllToSortedSet(key, Map.of("alice", 30.0, "bob", 10.0, "carol", 20.0));
		return key;
	}

	// --- Sorted sets ---

	@Test
	void valuesWithScores_comeBackInRankOrder_withTheirScores() {
		String key = leaderboard();

		assertThat(redis.getValuesWithScoresAscending(key, 0, -1, String.class)).containsExactly(
				new ScoredValue<>("bob", 10.0), new ScoredValue<>("carol", 20.0), new ScoredValue<>("alice", 30.0));
		assertThat(redis.getValuesWithScoresDescending(key, 0, 1, String.class)).containsExactly(
				new ScoredValue<>("alice", 30.0), new ScoredValue<>("carol", 20.0));
		assertThat(redis.getValuesWithScoresAscending(key("missing"), 0, -1, String.class)).isEmpty();
	}

	@Test
	void valuesWithScores_convertAPojoMember() {
		String key = key("pojo");
		redis.addToSortedSetWithScore(key, new Player("p1", 5_000_000_000L), 1);

		assertThat(redis.getValuesWithScoresDescending(key, 0, -1, Player.class))
				.containsExactly(new ScoredValue<>(new Player("p1", 5_000_000_000L), 1.0));
	}

	@Test
	void allFromSortedSet_convertsToTheClassAskedFor() {
		String key = key("longs");
		redis.addAllToSortedSet(key, Map.of(1L, 1.0, 2L, 2.0, 5_000_000_000L, 3.0));

		List<Long> ascending = redis.getAllFromSortedSetAscending(key, Long.class);

		assertThat(ascending).containsExactly(1L, 2L, 5_000_000_000L);
		assertThat(ascending.contains(1L)).isTrue();
		assertThat(redis.getAllFromSortedSetDescending(key, Long.class)).containsExactly(5_000_000_000L, 2L, 1L);
	}

	@Test
	void rangeByScore_isInclusive_paged_andTakesOpenEnds() {
		String key = leaderboard();

		assertThat(redis.getRangeByScore(key, 15, Double.POSITIVE_INFINITY, 0, 10, String.class))
				.containsExactly("carol", "alice");
		assertThat(redis.getRangeByScore(key, 10, 30, 1, 1, String.class)).containsExactly("carol");
		assertThat(redis.getRangeByScoreDescending(key, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, 0, 2,
				String.class)).containsExactly("alice", "carol");
		assertThat(redis.getRangeByScoreWithScores(key, 20, 30, 0, 10, String.class))
				.containsExactly(new ScoredValue<>("carol", 20.0), new ScoredValue<>("alice", 30.0));
		assertThat(redis.getRangeByScoreWithScoresDescending(key, 0, 20, 0, 10, String.class))
				.containsExactly(new ScoredValue<>("carol", 20.0), new ScoredValue<>("bob", 10.0));
	}

	@Test
	void rangeByScore_refusesANegativeOffsetOrNoCount() {
		assertThatThrownBy(() -> redis.getRangeByScore(key("k"), 0, 1, -1, 10, String.class))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> redis.getRangeByScoreWithScores(key("k"), 0, 1, 0, 0, String.class))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void scoreAndRank_areEmptyForANonMember() {
		String key = leaderboard();

		assertThat(redis.getScore(key, "alice")).contains(30.0);
		assertThat(redis.getScore(key, "zed")).isEmpty();
		assertThat(redis.getScores(key, List.of("alice", "zed", "bob")))
				.containsExactly(Optional.of(30.0), Optional.empty(), Optional.of(10.0));
		assertThat(redis.getScores(key, List.of())).isEmpty();
		assertThat(redis.getRank(key, "bob")).contains(0);
		assertThat(redis.getReverseRank(key, "bob")).contains(2);
		assertThat(redis.getRank(key, "zed")).isEmpty();
	}

	@Test
	void incrementScore_returnsTheNewScore_andStartsANewMemberAtZero() {
		String key = leaderboard();

		assertThat(redis.incrementScore(key, "bob", 25)).isEqualTo(35.0);
		assertThat(redis.incrementScore(key, "newbie", 5)).isEqualTo(5.0);

		RedisResult<Double> batched = redis.incrementScoreAsync(key, "bob", 1);
		redis.execute(List.of(batched));
		assertThat(batched.get()).isEqualTo(36.0);
	}

	@Test
	void conditionalAdds_reportWhetherTheyChangedTheSet() {
		String key = leaderboard();

		assertThat(redis.addToSortedSetIfAbsent(key, "alice", 99)).isFalse();
		assertThat(redis.getScore(key, "alice")).contains(30.0);
		assertThat(redis.addToSortedSetIfAbsent(key, "dave", 5)).isTrue();

		assertThat(redis.addToSortedSetIfGreater(key, "alice", 25)).isFalse();
		assertThat(redis.addToSortedSetIfGreater(key, "alice", 40)).isTrue();
		assertThat(redis.getScore(key, "alice")).contains(40.0);
	}

	@Test
	void removals_reportWhatTheyRemoved() {
		String key = leaderboard();

		assertThat(redis.removeFromSortedSet(key, "bob", "zed")).isTrue();
		assertThat(redis.removeFromSortedSet(key, "zed")).isFalse();
		assertThat(redis.removeFromSortedSet(key)).isFalse();
		assertThat(redis.getSortedSetSize(key)).isEqualTo(2);

		String scores = leaderboard();
		assertThat(redis.removeRangeByScore(scores, Double.NEGATIVE_INFINITY, 15)).isEqualTo(1);
		assertThat(redis.removeRangeByRank(scores, 0, 0)).isEqualTo(1);
		assertThat(redis.getAllFromSortedSetAscending(scores, String.class)).containsExactly("alice");
	}

	@Test
	void batchedRemovals_applyWhenTheBatchRuns() {
		String key = leaderboard();
		redis.addToSortedSetWithScore(key, "dave", 40);

		redis.execute(List.of(redis.removeFromSortedSetAsync(key, "bob"), redis.removeRangeByRankAsync(key, -1, -1),
				redis.removeRangeByScoreAsync(key, 20, 20)));

		assertThat(redis.getAllFromSortedSetAscending(key, String.class)).containsExactly("alice");
	}

	@Test
	void trimToTop_keepsTheHighestScored() {
		String key = leaderboard();

		assertThat(redis.trimSortedSetToTop(key, 2)).isEqualTo(1);
		assertThat(redis.getAllFromSortedSetDescending(key, String.class)).containsExactly("alice", "carol");
		assertThat(redis.trimSortedSetToTop(key, 5)).isZero();
		assertThat(redis.trimSortedSetToTop(key, 0)).isEqualTo(2);
		assertThatThrownBy(() -> redis.trimSortedSetToTop(key, -1)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void sizeAndCount() {
		String key = leaderboard();

		assertThat(redis.getSortedSetSize(key)).isEqualTo(3);
		assertThat(redis.getSortedSetSize(key("missing"))).isZero();
		assertThat(redis.countInScoreRange(key, 10, 20)).isEqualTo(2);
	}

	@Test
	void pops_takeFromEachEnd_withScores() {
		String key = leaderboard();

		assertThat(redis.popLowest(key, 2, String.class))
				.containsExactly(new ScoredValue<>("bob", 10.0), new ScoredValue<>("carol", 20.0));
		assertThat(redis.popHighest(key, 5, String.class)).containsExactly(new ScoredValue<>("alice", 30.0));
		assertThat(redis.popLowest(key, 1, String.class)).isEmpty();
		assertThatThrownBy(() -> redis.popHighest(key, 0, String.class)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void addAllToSortedSet_takesATypedMap() {
		Map<String, Double> typed = new LinkedHashMap<>();
		typed.put("x", 1.0);

		redis.addAllToSortedSet(key("typed"), typed);
		redis.execute(List.of(redis.addAllToSortedSetAsync(key("typed"), Map.of("y", 2.0))));

		assertThat(redis.getAllFromSortedSetAscending(key("typed"), String.class)).containsExactly("x", "y");
	}

	@Test
	void addToSortedSetAsync_scoresAtExecution_notWhenBuilt() throws Exception {
		RedisCommand add = redis.addToSortedSetAsync(key("stamp"), "late");
		Thread.sleep(300);
		long beforeExecute = System.currentTimeMillis();

		redis.execute(List.of(add));

		assertThat(redis.getScore(key("stamp"), "late")).hasValueSatisfying(score -> assertThat(score).isGreaterThanOrEqualTo(beforeExecute));
	}

	// --- Sets ---

	@Test
	void sets_addRemoveAndLookup() {
		String key = key("set");

		assertThat(redis.addToSet(key, "a")).isTrue();
		assertThat(redis.addToSet(key, "a")).isFalse();
		assertThat(redis.addAllToSet(key, List.of("a", "b", "c"))).isEqualTo(2);
		assertThat(redis.addAllToSet(key, List.of())).isZero();
		assertThat(redis.isMemberOfSet(key, "b")).isTrue();
		assertThat(redis.getMembersPresentInSet(key, List.of("a", "z", "c"), String.class)).containsExactlyInAnyOrder("a", "c");
		assertThat(redis.getMembersPresentInSet(key, List.of(), String.class)).isEmpty();
		assertThat(redis.removeFromSet(key, "a", "z")).isTrue();
		assertThat(redis.removeFromSet(key, "z")).isFalse();
		assertThat(redis.removeFromSet(key)).isFalse();
		assertThat(redis.getAllFromSet(key, String.class)).containsExactlyInAnyOrder("b", "c");
		assertThat(redis.getSetSize(key)).isEqualTo(2);

		redis.execute(List.of(redis.addToSetAsync(key, "d"), redis.removeFromSetAsync(key, "b")));
		assertThat(redis.getAllFromSet(key, String.class)).containsExactlyInAnyOrder("c", "d");

		redis.execute(List.of(redis.deleteSetAsync(key)));
		assertThat(redis.getSetSize(key)).isZero();
		redis.addToSet(key, "e");
		redis.deleteSet(key);
		assertThat(redis.countExisting(key)).isZero();
	}

	@Test
	void setMembers_convertToTheClassAskedFor() {
		String key = key("longs");
		redis.addAllToSet(key, List.of(1L, 5_000_000_000L));

		assertThat(redis.getAllFromSet(key, Long.class)).containsExactlyInAnyOrder(1L, 5_000_000_000L);
	}

	// --- Buckets and keys ---

	@Test
	void setIfAbsent_writesOnlyTheFirstTime_withItsTtl() {
		String key = key("claim");

		assertThat(redis.setInBucketIfAbsent(key, "first", Duration.ofMinutes(1))).isTrue();
		assertThat(redis.setInBucketIfAbsent(key, "second", Duration.ofMinutes(1))).isFalse();
		assertThat(redis.getFromBucket(key, String.class)).contains("first");
		assertThat(redis.getTtl(key)).hasValueSatisfying(ttl -> assertThat(ttl).isPositive());

		RedisResult<Boolean> batched = redis.setInBucketIfAbsentAsync(key("claim2"), "x", Duration.ofMinutes(1));
		redis.execute(List.of(batched));
		assertThat(batched.get()).isTrue();
	}

	@Test
	void keepTtl_replacesTheValue_andLeavesTheTtl() {
		String key = key("keep");
		redis.setInBucketWithTTL(key, "old", Duration.ofMinutes(5));

		redis.setInBucketKeepTtl(key, "new");

		assertThat(redis.getFromBucket(key, String.class)).contains("new");
		assertThat(redis.getTtl(key)).hasValueSatisfying(ttl -> assertThat(ttl).isGreaterThan(Duration.ofMinutes(4)));
	}

	@Test
	void getAllFromBuckets_leavesMissingKeysOut_inTheOrderAsked() {
		redis.setInBucket(key("b"), 2L);
		redis.setInBucket(key("a"), 5_000_000_000L);

		Map<String, Long> values = redis.getAllFromBuckets(List.of(key("a"), key("missing"), key("b")), Long.class);

		assertThat(values).containsExactly(Map.entry(key("a"), 5_000_000_000L), Map.entry(key("b"), 2L));
		assertThat(redis.getAllFromBuckets(List.of(), Long.class)).isEmpty();
	}

	@Test
	void getAndSet_returnsThePreviousValue_andPinsTheTtl() {
		String key = key("swap");

		assertThat(redis.getAndSetInBucket(key, "one", Duration.ofMinutes(1), String.class)).isEmpty();
		assertThat(redis.getAndSetInBucket(key, "two", Duration.ofMinutes(1), String.class)).contains("one");
		assertThat(redis.getTtl(key)).isPresent();
	}

	@Test
	void getAndExpire_readsAndResetsTheTtl() {
		String key = key("slide");
		redis.setInBucketWithTTL(key, "v", Duration.ofSeconds(5));

		assertThat(redis.getFromBucketAndExpire(key, Duration.ofMinutes(10), String.class)).contains("v");

		assertThat(redis.getTtl(key)).hasValueSatisfying(ttl -> assertThat(ttl).isGreaterThan(Duration.ofMinutes(9)));
		assertThat(redis.getFromBucketAndExpire(key("missing"), Duration.ofMinutes(1), String.class)).isEmpty();
	}

	@Test
	void ttl_expireAndPersist() {
		String key = key("ttl");
		redis.setInBucket(key, "v");

		assertThat(redis.getTtl(key)).as("no ttl").isEmpty();
		assertThat(redis.getTtl(key("missing"))).as("missing").isEmpty();
		assertThat(redis.expire(key, Duration.ofMinutes(1))).isTrue();
		assertThat(redis.getTtl(key)).isPresent();
		assertThat(redis.expire(key("missing"), Duration.ofMinutes(1))).isFalse();
		assertThat(redis.persist(key)).isTrue();
		assertThat(redis.getTtl(key)).isEmpty();

		redis.execute(List.of(redis.setInBucketAsync(key, "w"), redis.expireAsync(key, Duration.ofMinutes(1))));
		assertThat(redis.getTtl(key)).isPresent();
		assertThatThrownBy(() -> redis.expire(key, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void deleteKeys_countsWhatExisted_ofAnyType() {
		redis.setInBucket(key("bucket"), "v");
		redis.putInMap(key("map"), "f", "v");

		assertThat(redis.countExisting(key("bucket"), key("map"), key("missing"))).isEqualTo(2);
		assertThat(redis.deleteKeys(key("bucket"), key("map"), key("missing"))).isEqualTo(2);
		assertThat(redis.countExisting(key("bucket"), key("map"))).isZero();
		assertThat(redis.deleteKeys()).isZero();
		assertThat(redis.countExisting()).isZero();
	}

	@Test
	void subMillisecondTtl_isRefused() {
		assertThatThrownBy(() -> redis.setInBucketWithTTL(key("k"), "v", Duration.ofNanos(500)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("at least 1 ms");
		assertThatThrownBy(() -> redis.setInBucketIfAbsent(key("k"), "v", null))
				.isInstanceOf(IllegalArgumentException.class);
	}

	// --- Maps ---

	@Test
	void putInMap_andPutIfAbsent() {
		String key = key("map");

		redis.putInMap(key, "f", 1L);
		assertThat(redis.putInMapIfAbsent(key, "f", 2L)).isFalse();
		assertThat(redis.putInMapIfAbsent(key, "g", 3L)).isTrue();

		assertThat(redis.getValueFromMap(key, "f", Long.class)).contains(1L);
		assertThat(redis.getValueFromMap(key, "g", Long.class)).contains(3L);
	}

	@Test
	void incrementInMap_countsFromZero_andAddsToAWrittenField() {
		String key = key("map");
		redis.putInMap(key, "hits", 5L);

		assertThat(redis.incrementInMap(key, "hits", 2)).isEqualTo(7L);
		assertThat(redis.incrementInMap(key, "misses", 1)).isEqualTo(1L);

		RedisResult<Long> batched = redis.incrementInMapAsync(key, "hits", -3);
		redis.execute(List.of(batched));
		assertThat(batched.get()).isEqualTo(4L);
		assertThat(redis.getValueFromMap(key, "hits", Long.class)).contains(4L);
	}

	@Test
	void putAllInMap_aClearedPropertyRemovesItsField() {
		String key = key("account");
		redis.putAllInMap(key, new Account("a1", "old-nick", 10L));

		redis.putAllInMap(key, new Account("a1", null, 20L));

		assertThat(redis.getAllFromMap(key, Account.class)).contains(new Account("a1", null, 20L));
		assertThat(redis.existsHashInMap(key, "nickname")).isFalse();
	}

	@Test
	void putAllInMapAsync_andWithTtl_clearNullPropertiesToo() {
		String key = key("account");
		redis.putAllInMap(key, new Account("a1", "old-nick", 10L));

		redis.execute(List.of(redis.putAllInMapAsync(key, new Account("a1", null, 11L))));
		assertThat(redis.existsHashInMap(key, "nickname")).isFalse();

		redis.putAllInMap(key, new Account("a1", "back", 12L));
		redis.execute(List.of(redis.putAllInMapWithTTLAsync(key, new Account("a1", null, 13L), Duration.ofMinutes(1))));
		assertThat(redis.existsHashInMap(key, "nickname")).isFalse();
		assertThat(redis.getTtl(key)).isPresent();

		redis.putAllInMap(key, new Account("a1", "again", 14L));
		redis.putAllInMapWithTTL(key, new Account("a1", null, 15L), Duration.ofMinutes(1));
		assertThat(redis.getAllFromMap(key, Account.class)).contains(new Account("a1", null, 15L));
	}

	@Test
	void putAllInMap_withOnlyNullFields_removesThem() {
		String key = key("map");
		redis.putAllInMap(key, Map.of("keep", "k", "drop", "d"));
		Map<String, Object> onlyNull = new LinkedHashMap<>();
		onlyNull.put("drop", null);

		redis.putAllInMap(key, onlyNull);

		assertThat(redis.existsHashInMap(key, "drop")).isFalse();
		assertThat(redis.getValueFromMap(key, "keep", String.class)).contains("k");
	}

	@Test
	void putAllInMapWithTTLAsync_withAnEmptyObject_leavesTheTtlAlone_likeTheSyncVariant() {
		String key = key("map");
		redis.putAllInMap(key, Map.of("a", 1));

		redis.execute(List.of(redis.putAllInMapWithTTLAsync(key, Map.of(), Duration.ofMinutes(1))));
		redis.putAllInMapWithTTL(key, Map.of(), Duration.ofMinutes(1));

		assertThat(redis.getTtl(key)).isEmpty();
	}

	// --- Counters ---

	@Test
	void counters_readIncrementAndDecrement() {
		String key = key("counter");

		assertThat(redis.getCounter(key)).isZero();
		assertThat(redis.incrementCounterBy(key, 5)).isEqualTo(5L);
		assertThat(redis.decrementCounter(key)).isEqualTo(4L);
		assertThat(redis.incrementCounterBy(key, -4)).isZero();

		RedisResult<Long> incremented = redis.incrementCounterAsync(key);
		RedisResult<Long> byTen = redis.incrementCounterByAsync(key, 10);
		RedisResult<Long> read = redis.getCounterAsync(key);
		redis.execute(List.of(incremented, byTen, read));
		assertThat(incremented.get()).isEqualTo(1L);
		assertThat(byTen.get()).isEqualTo(11L);
		assertThat(read.get()).isEqualTo(11L);
	}

	@Test
	void incrementCounterWithTTL_pinsATtlOnACounterThatHasNone() {
		String key = key("window");
		redis.incrementCounter(key);

		assertThat(redis.incrementCounterWithTTL(key, Duration.ofSeconds(30))).isEqualTo(2L);

		assertThat(redis.getTtl(key)).hasValueSatisfying(ttl -> assertThat(ttl).isPositive());
	}

	@Test
	void incrementCounterWithTTL_keepsTheWindowsTtl_onLaterIncrements() throws Exception {
		String key = key("window");
		redis.incrementCounterWithTTL(key, Duration.ofSeconds(30));
		Thread.sleep(50);

		redis.incrementCounterWithTTL(key, Duration.ofMinutes(10));

		assertThat(redis.getTtl(key)).hasValueSatisfying(ttl -> assertThat(ttl).isLessThan(Duration.ofSeconds(30)));
	}

	@Test
	void incrementCounterWithTTLAsync_handsBackTheCount() {
		RedisResult<Long> first = redis.incrementCounterWithTTLAsync(key("window"), Duration.ofSeconds(30));
		RedisResult<Long> second = redis.incrementCounterWithTTLAsync(key("window"), Duration.ofSeconds(30));
		redis.execute(List.of(first, second));

		assertThat(first.get()).isEqualTo(1L);
		assertThat(second.get()).isEqualTo(2L);
	}

	// --- Bitmaps, batched reads ---

	@Test
	void batchedBitWrites() {
		String key = key("bits");

		redis.execute(List.of(redis.setBitAsync(key, 3L, true)));
		assertThat(redis.getBit(key, 3L)).isTrue();
		assertThatThrownBy(() -> redis.setBitAsync(key, -1L, true)).isInstanceOf(IllegalArgumentException.class);

		redis.execute(List.of(redis.deleteBitSetAsync(key)));
		assertThat(redis.countExisting(key)).isZero();
	}

	@Test
	void batchedReads_handBackTheirReplies() {
		redis.setInBucket(key("bucket"), new Player("p1", 7));
		redis.putInMap(key("map"), "f", 9L);
		String board = leaderboard();

		RedisResult<Optional<Player>> bucket = redis.getFromBucketAsync(key("bucket"), Player.class);
		RedisResult<Optional<Player>> missing = redis.getFromBucketAsync(key("missing"), Player.class);
		RedisResult<Optional<Long>> field = redis.getValueFromMapAsync(key("map"), "f", Long.class);
		RedisResult<Optional<Double>> score = redis.getScoreAsync(board, "alice");
		RedisResult<Optional<Double>> noScore = redis.getScoreAsync(board, "zed");
		redis.execute(List.of(bucket, missing, field, score, noScore));

		assertThat(bucket.get()).contains(new Player("p1", 7));
		assertThat(missing.get()).isEmpty();
		assertThat(field.get()).contains(9L);
		assertThat(score.get()).contains(30.0);
		assertThat(noScore.get()).isEmpty();
	}

	@Test
	void aResultReadBeforeItsBatchRan_isRefused() {
		RedisResult<Long> notSent = redis.getCounterAsync(key("counter"));

		assertThatThrownBy(notSent::get).isInstanceOf(IllegalStateException.class);
	}
}
