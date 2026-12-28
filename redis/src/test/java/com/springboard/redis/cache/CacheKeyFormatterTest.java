package com.springboard.redis.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class CacheKeyFormatterTest {

	private static final String TEMPLATE_TWO_SLOTS = "%{tenantId}:Wallet:%{walletId}";
	private static final String TEMPLATE_THREE_SLOTS = "%{tenantId}:Tournaments:%{roomId}:Participants:%{playerId}";

	@Test
	void getConfigKey_happyPath() {
		String key = CacheKeyFormatter.getConfigKey(TEMPLATE_TWO_SLOTS, "tenant-42", "wallet-99");
		assertThat(key).isEqualTo("Config:tenant-42:Wallet:wallet-99");
	}

	@Test
	void getDataKey_happyPath() {
		String key = CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "tenant-42", "wallet-99");
		assertThat(key).isEqualTo("Data:tenant-42:Wallet:wallet-99");
	}

	@Test
	void getLockKey_happyPath() {
		String key = CacheKeyFormatter.getLockKey(TEMPLATE_TWO_SLOTS, "tenant-42", "wallet-99");
		assertThat(key).isEqualTo("Lock:tenant-42:Wallet:wallet-99");
	}

	@Test
	void getQueueKey_happyPath() {
		String key = CacheKeyFormatter.getQueueKey(TEMPLATE_TWO_SLOTS, "tenant-42", "wallet-99");
		assertThat(key).isEqualTo("Queue:tenant-42:Wallet:wallet-99");
	}

	/**
	 * The reason the queue namespace exists at all: an operator flushing or scanning one category must
	 * not be able to touch another. If any prefix were a prefix of another, a {@code Data:*} scan would
	 * match queue keys and a cache flush could delete unprocessed jobs.
	 */
	@Test
	void theFourPrefixesAreMutuallyDisjoint() {
		List<String> keys = List.of(
				CacheKeyFormatter.getConfigKey(TEMPLATE_TWO_SLOTS, "t", "w"),
				CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "t", "w"),
				CacheKeyFormatter.getLockKey(TEMPLATE_TWO_SLOTS, "t", "w"),
				CacheKeyFormatter.getQueueKey(TEMPLATE_TWO_SLOTS, "t", "w"));

		assertThat(keys).containsExactly(
				"Config:t:Wallet:w", "Data:t:Wallet:w", "Lock:t:Wallet:w", "Queue:t:Wallet:w");
		assertThat(keys).doesNotHaveDuplicates();
		for (String outer : keys) {
			for (String inner : keys) {
				if (!outer.equals(inner)) {
					assertThat(outer)
							.as("%s must not be a prefix of %s, or a scan of one would match the other",
									inner, outer)
							.doesNotStartWith(inner);
				}
			}
		}
	}

	@Test
	void getQueueKey_blankArg_throws_namingPlaceholder() {
		assertThatThrownBy(() -> CacheKeyFormatter.getQueueKey(TEMPLATE_TWO_SLOTS, "tenant-1", "  "))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("placeholder 'walletId'")
				.hasMessageContaining("is null or blank");
	}

	@Test
	void sameTemplate_acrossPrefixes_differsOnlyInPrefix() {
		String data = CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "t", "w");
		String lock = CacheKeyFormatter.getLockKey(TEMPLATE_TWO_SLOTS, "t", "w");
		assertThat(data).isEqualTo("Data:t:Wallet:w");
		assertThat(lock).isEqualTo("Lock:t:Wallet:w");
		assertThat(data.substring("Data".length())).isEqualTo(lock.substring("Lock".length()));
	}

	@Test
	void bindingIsPositional_notNamed() {
		String template = "%{a}:mid:%{b}";

		String inOrder = CacheKeyFormatter.getDataKey(template, "X", "Y");
		String swapped = CacheKeyFormatter.getDataKey(template, "Y", "X");

		assertThat(inOrder).isEqualTo("Data:X:mid:Y");
		assertThat(swapped).isEqualTo("Data:Y:mid:X");
	}

	@Test
	void threeSlotTemplate_happyPath() {
		String key = CacheKeyFormatter.getDataKey(TEMPLATE_THREE_SLOTS, "t", "r", "p");
		assertThat(key).isEqualTo("Data:t:Tournaments:r:Participants:p");
	}

	@Test
	void fewerArgsThanPlaceholders_throws() {
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "only-one"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("expects 2 args, got 1")
				.hasMessageContaining(TEMPLATE_TWO_SLOTS);
	}

	@Test
	void moreArgsThanPlaceholders_throws() {
		assertThatThrownBy(
				() -> CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "a", "b", "c"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("expects 2 args, got 3");
	}

	@Test
	void blankArg_throws_namingPlaceholder() {
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "tenant-1", "   "))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("placeholder 'walletId'")
				.hasMessageContaining("is null or blank");
	}

	@Test
	void emptyArg_throws() {
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, "tenant-1", ""))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("placeholder 'walletId'");
	}

	@Test
	void nullArg_throws_namingPlaceholder() {
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey(TEMPLATE_TWO_SLOTS, null, "wallet-1"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("placeholder 'tenantId'")
				.hasMessageContaining("is null or blank");
	}

	@Test
	void parseCache_returnsSameInstanceOnRepeatedLookups() {
		KeyTemplates templates = new KeyTemplates();
		String uniqueTemplate = "%{cacheIdentityProbe}:Unique:%{uniqueSlot}";
		KeyTemplates.ParsedTemplate first = templates.parse(uniqueTemplate);
		KeyTemplates.ParsedTemplate second = templates.parse(uniqueTemplate);
		assertThat(second).isSameAs(first);
		assertThat(first.slotCount()).isEqualTo(2);
	}

	@Test
	void concurrentParse_returnsNonNullForAllThreads() throws Exception {
		KeyTemplates templates = new KeyTemplates();
		String uniqueTemplate = "%{concurrentProbe}:racy:%{slot2}:%{slot3}";
		int threads = 32;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			CountDownLatch done = new CountDownLatch(threads);
			List<KeyTemplates.ParsedTemplate> results =
					java.util.Collections.synchronizedList(new java.util.ArrayList<>(threads));

			for (int i = 0; i < threads; i++) {
				pool.submit(() -> {
					try {
						start.await();
						results.add(templates.parse(uniqueTemplate));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					} finally {
						done.countDown();
					}
				});
			}
			start.countDown();
			assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(results).hasSize(threads);
			assertThat(results).allSatisfy(parsed -> {
				assertThat(parsed).isNotNull();
				assertThat(parsed.slotCount()).isEqualTo(3);
			});
			KeyTemplates.ParsedTemplate winner = results.get(0);
			assertThat(results).allMatch(p -> p == winner,
					"all threads should observe the same cached ParsedTemplate instance");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void templatesWithoutAPlaceholder_areNotCached_soPreformattedKeysDontGrowTheCache() {
		KeyTemplates templates = new KeyTemplates();

		for (int i = 0; i < 1_000; i++) {
			assertThat(templates.format("Data", "User:" + i + ":Profile")).isEqualTo("Data:User:" + i + ":Profile");
		}

		assertThat(templates.cachedTemplates()).isZero();
	}

	@Test
	void cacheStopsGrowingAtItsCap_andTemplatesPastItStillFormat() {
		KeyTemplates templates = new KeyTemplates();

		for (int i = 0; i < KeyTemplates.MAX_CACHED_TEMPLATES + 500; i++) {
			assertThat(templates.format("Data", "User:" + i + ":%{field}", "x")).isEqualTo("Data:User:" + i + ":x");
		}

		assertThat(templates.cachedTemplates()).isEqualTo(KeyTemplates.MAX_CACHED_TEMPLATES);
	}

	@Test
	void templateWithoutPlaceholder_stillRefusesArgs() {
		assertThatThrownBy(() -> CacheKeyFormatter.getDataKey("Static:Key", "unexpected"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("expects 0 args");
	}
}
