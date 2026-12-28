package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.springboard.redis.lock.DistributedLockClient;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.springboard.redis.TestRedis;

/**
 * Live-Redis verification for {@link CacheKeyFormatter}.
 *
 * <p>Runs against Redis in Docker ({@link TestRedis}); skipped where Docker is absent.
 *
 * <p>The lock-path test is the load-bearing one — it's the only check that pairs
 * {@link CacheKeyFormatter#getLockKey} with
 * {@link DistributedLockClient#runWithLock} end-to-end. The data/config paths are
 * mostly belt-and-braces (Redis accepts any UTF-8 string as a key), kept for
 * symmetry.
 */
@Testcontainers(disabledWithoutDocker = true)
class CacheKeyFormatterIntegrationTest {

	private static final String TEMPLATE = "%{tenantId}:Tournaments:%{roomId}";

	private static RedissonClient redisson;
	private static RedisClient redisClient;
	private static DistributedLockClient distributedLockClient;

	@BeforeAll
	static void connect() {
		String url = TestRedis.url();
		redisson = RedissonClientBuilder.builder()
				.mode("standalone")
				.uri(url)
				.applicationName("CacheKeyFormatterIntegrationTest")
				.build();
		redisClient = new RedisClient(redisson);
		distributedLockClient = new DistributedLockClient(redisson);
	}

	@AfterAll
	static void disconnect() {
		if (redisson != null) {
			redisson.shutdown();
		}
	}

	@Test
	void dataPath_endToEnd() {
		String key = CacheKeyFormatter.getDataKey(TEMPLATE, "it-tenant", "it-room");
		assertThat(key).isEqualTo("Data:it-tenant:Tournaments:it-room");

		try {
			redisClient.setInBucket(key, "hello-data");
			Optional<String> roundTrip = redisClient.getFromBucket(key, String.class);
			assertThat(roundTrip).contains("hello-data");

			List<String> matches = redisson.getKeys()
					.getKeysStreamByPattern("Data:it-tenant:Tournaments:*")
					.toList();
			assertThat(matches).contains(key);
		} finally {
			redisClient.deleteBucket(key);
		}
	}

	@Test
	void lockPath_endToEnd() {
		String lockKey = CacheKeyFormatter.getLockKey(TEMPLATE, "it-tenant", "it-room");
		assertThat(lockKey).isEqualTo("Lock:it-tenant:Tournaments:it-room");

		AtomicBoolean ran = new AtomicBoolean(false);
		distributedLockClient.runWithLock(lockKey, 2, TimeUnit.SECONDS, () -> ran.set(true));
		assertThat(ran).isTrue();

		AtomicBoolean ranAgain = new AtomicBoolean(false);
		distributedLockClient.runWithLock(lockKey, 2, TimeUnit.SECONDS, () -> ranAgain.set(true));
		assertThat(ranAgain).isTrue();
	}

	@Test
	void configPath_endToEnd() {
		String key = CacheKeyFormatter.getConfigKey(TEMPLATE, "it-tenant", "it-room");
		assertThat(key).isEqualTo("Config:it-tenant:Tournaments:it-room");

		try {
			redisClient.setInBucket(key, "hello-config");
			Optional<String> roundTrip = redisClient.getFromBucket(key, String.class);
			assertThat(roundTrip).contains("hello-config");

			List<String> matches = redisson.getKeys()
					.getKeysStreamByPattern("Config:it-tenant:Tournaments:*")
					.toList();
			assertThat(matches).contains(key);
		} finally {
			redisClient.deleteBucket(key);
		}
	}

	@Test
	void negativeCases_throwBeforeAnyRedisSideEffect() {
		String canaryPattern = "Data:it-negative*";
		assertThat(redisson.getKeys().getKeysStreamByPattern(canaryPattern).toList()).isEmpty();

		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE, "it-negative"))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE, "it-negative", ""))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE, null, "room"))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE, "it-negative", "room", "extra"))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(redisson.getKeys().getKeysStreamByPattern(canaryPattern).toList()).isEmpty();
	}
}
