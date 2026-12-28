package com.springboard.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class RedissonClientsTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner();

	private final RedissonClient main = mock(RedissonClient.class);
	private final RedissonClient other = mock(RedissonClient.class);

	private RedissonClient forArea(org.springframework.context.ApplicationContext context, RedisArea area) {
		return new RedissonClients(context).forArea(area);
	}

	@Test
	void oneClient_servesEveryArea_whateverItsName() {
		runner.withBean("anyName", RedissonClient.class, () -> main).run(context -> {
			for (RedisArea area : RedisArea.values()) {
				assertThat(forArea(context, area)).as(area.name()).isSameAs(main);
			}
		});
	}

	@Test
	void anAreaBean_movesOnlyThatArea_andTheOtherClientIsMainWithoutPrimary() {
		runner.withBean("redissonClient", RedissonClient.class, () -> main)
				.withBean("queueRedissonClient", RedissonClient.class, () -> other)
				.run(context -> {
					assertThat(forArea(context, RedisArea.QUEUE)).isSameAs(other);
					assertThat(forArea(context, RedisArea.CACHE)).isSameAs(main);
					assertThat(forArea(context, RedisArea.LOCK)).isSameAs(main);
					assertThat(forArea(context, RedisArea.MESSAGING)).isSameAs(main);
				});
	}

	@Configuration
	static class SharedSecondEndpoint {

		static final RedissonClient MAIN = mock(RedissonClient.class);
		static final RedissonClient EVENTS = mock(RedissonClient.class);

		@Bean
		RedissonClient redissonClient() {
			return MAIN;
		}

		@Bean(name = { "messagingRedissonClient", "queueRedissonClient" })
		RedissonClient eventsRedissonClient() {
			return EVENTS;
		}
	}

	@Test
	void oneBeanWithTwoAreaNames_servesBothAreas() {
		runner.withUserConfiguration(SharedSecondEndpoint.class).run(context -> {
			assertThat(forArea(context, RedisArea.MESSAGING)).isSameAs(SharedSecondEndpoint.EVENTS);
			assertThat(forArea(context, RedisArea.QUEUE)).isSameAs(SharedSecondEndpoint.EVENTS);
			assertThat(forArea(context, RedisArea.CACHE)).isSameAs(SharedSecondEndpoint.MAIN);
			assertThat(forArea(context, RedisArea.LOCK)).isSameAs(SharedSecondEndpoint.MAIN);
		});
	}

	@Test
	void twoUnnamedClients_usePrimary() {
		runner.withBean("first", RedissonClient.class, () -> other)
				.withBean("second", RedissonClient.class, () -> main, definition -> definition.setPrimary(true))
				.run(context -> assertThat(forArea(context, RedisArea.CACHE)).isSameAs(main));
	}

	@Test
	void twoUnnamedClients_withoutPrimary_failWithWhatToDo() {
		runner.withBean("first", RedissonClient.class, () -> main)
				.withBean("second", RedissonClient.class, () -> other)
				.run(context -> {
					try {
						forArea(context, RedisArea.LOCK);
						throw new AssertionError("expected a failure");
					} catch (IllegalStateException e) {
						assertThat(e.getMessage()).contains("LOCK", "[first, second]", "@Primary", "lockRedissonClient");
					}
				});
	}

	@Test
	void onlyAnotherAreasClient_failsInsteadOfBorrowingIt() {
		runner.withBean("queueRedissonClient", RedissonClient.class, () -> other).run(context -> {
			assertThat(forArea(context, RedisArea.QUEUE)).isSameAs(other);
			try {
				forArea(context, RedisArea.CACHE);
				throw new AssertionError("expected a failure");
			} catch (IllegalStateException e) {
				assertThat(e.getMessage()).contains("CACHE", "main client", "cacheRedissonClient");
			}
		});
	}

	@Test
	void everyAreaNamed_needsNoMainClient() {
		RedissonClient cache = mock(RedissonClient.class);
		RedissonClient lock = mock(RedissonClient.class);
		RedissonClient messaging = mock(RedissonClient.class);
		RedissonClient queue = mock(RedissonClient.class);
		runner.withBean("cacheRedissonClient", RedissonClient.class, () -> cache)
				.withBean("lockRedissonClient", RedissonClient.class, () -> lock)
				.withBean("messagingRedissonClient", RedissonClient.class, () -> messaging)
				.withBean("queueRedissonClient", RedissonClient.class, () -> queue)
				.run(context -> {
					assertThat(forArea(context, RedisArea.CACHE)).isSameAs(cache);
					assertThat(forArea(context, RedisArea.LOCK)).isSameAs(lock);
					assertThat(forArea(context, RedisArea.MESSAGING)).isSameAs(messaging);
					assertThat(forArea(context, RedisArea.QUEUE)).isSameAs(queue);
				});
	}
}
