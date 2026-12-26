package com.springboard.jpa.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs against a real primary and a streaming-replication hot standby, such as the local Docker
 * stack (primary on 5432, replica on 5433). Opt in with {@code -Dspringboard.it.local-stack=true};
 * override the defaults with {@code -Dspringboard.it.postgres.writer-url=…}, {@code …reader-url},
 * {@code …username}, {@code …password}. Everything lives in its own schema.
 *
 * <p>{@code pg_is_in_recovery()} is true only on the standby, so it shows where a statement ran.
 */
@EnabledIfSystemProperty(named = "springboard.it.local-stack", matches = "true")
@SpringBootTest(classes = TestJpaApplication.class)
class SpringboardJpaLocalStackIntegrationTest {

	private static final String SCHEMA = "springboard_jpa_it";
	private static final Duration REPLICATION_TIMEOUT = Duration.ofSeconds(10);

	@DynamicPropertySource
	static void datasources(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> withSchema(property("writer-url", "jdbc:postgresql://localhost:5432/springboard")));
		registry.add("springboard.datasource.reader.url", () -> withSchema(property("reader-url", "jdbc:postgresql://localhost:5433/springboard")));
		registry.add("spring.datasource.username", () -> property("username", "springboard"));
		registry.add("spring.datasource.password", () -> property("password", "springboard"));
		registry.add("spring.datasource.hikari.data-source-properties.reWriteBatchedInserts", () -> "true");
		registry.add("spring.flyway.schemas", () -> SCHEMA);
		registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
	}

	static String property(String name, String fallback) {
		return System.getProperty("springboard.it.postgres." + name, fallback);
	}

	static String withSchema(String url) {
		return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
	}

	@Autowired
	private WalletJpaRepository walletJpaRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@BeforeEach
	void emptyTable() {
		jdbcTemplate.execute("TRUNCATE wallet");
		await().atMost(REPLICATION_TIMEOUT).until(() -> readerRowCount() == 0);
	}

	private TransactionTemplate readOnly() {
		TransactionTemplate template = new TransactionTemplate(transactionManager);
		template.setReadOnly(true);
		return template;
	}

	private TransactionTemplate readWrite() {
		return new TransactionTemplate(transactionManager);
	}

	private boolean onStandby() {
		return Boolean.TRUE.equals(jdbcTemplate.queryForObject("select pg_is_in_recovery()", Boolean.class));
	}

	private long readerRowCount() {
		Long count = readOnly().execute(status -> walletJpaRepository.count());
		return count;
	}

	private long writerRowCount() {
		Long count = readWrite().execute(status -> walletJpaRepository.count());
		return count;
	}

	private WalletEntity newWallet(long userId, long balance) {
		return WalletEntity.builder().userId(userId).balance(balance).build();
	}

	@Test
	void readOnlyRunsOnStandby_readWriteAndNoTransactionOnPrimary() {
		Boolean readOnlyOnStandby = readOnly().execute(status -> onStandby());
		Boolean readWriteOnStandby = readWrite().execute(status -> onStandby());

		assertThat(readOnlyOnStandby).isTrue();
		assertThat(readWriteOnStandby).isFalse();
		assertThat(onStandby()).isFalse();
	}

	@Test
	void flywaySchema_reachesTheStandbyThroughReplication() {
		String historyTable = "select count(*) from information_schema.tables where table_schema = ? and table_name = 'flyway_schema_history'";
		Integer onStandby = readOnly().execute(status -> jdbcTemplate.queryForObject(historyTable, Integer.class, SCHEMA));

		assertThat(onStandby).isEqualTo(1);
	}

	@Test
	void write_isVisibleOnPrimaryAtOnce_andOnStandbyAfterReplication() {
		WalletEntity saved = walletJpaRepository.save(newWallet(1L, 100L));

		Boolean onPrimary = readWrite().execute(status -> walletJpaRepository.findById(saved.getId()).isPresent());
		assertThat(onPrimary).isTrue();

		await().atMost(REPLICATION_TIMEOUT).untilAsserted(() -> {
			WalletEntity replicated = readOnly().execute(status -> walletJpaRepository.findById(saved.getId()).orElse(null));
			assertThat(replicated).isNotNull();
			assertThat(replicated.getBalance()).isEqualTo(100L);
			assertThat(replicated.getVersion()).isZero();
		});
	}

	@Test
	void update_replicatesWithItsVersion() {
		WalletEntity saved = walletJpaRepository.save(newWallet(1L, 100L));
		saved.setBalance(150L);
		walletJpaRepository.saveAndFlush(saved);

		await().atMost(REPLICATION_TIMEOUT).untilAsserted(() -> {
			WalletEntity replicated = readOnly().execute(status -> walletJpaRepository.findById(saved.getId()).orElseThrow());
			assertThat(replicated.getBalance()).isEqualTo(150L);
			assertThat(replicated.getVersion()).isEqualTo(1);
		});
	}

	@Test
	void readWriteTransaction_readsItsOwnWrite() {
		List<Long> balances = readWrite().execute(status -> {
			walletJpaRepository.save(newWallet(2L, 200L));
			return walletJpaRepository.findAll().stream().map(WalletEntity::getBalance).toList();
		});

		assertThat(balances).containsExactly(200L);
	}

	@Test
	void jdbcWrite_inReadOnlyTransaction_isRejected() {
		assertThatThrownBy(() -> readOnly().executeWithoutResult(status ->
				jdbcTemplate.update("INSERT INTO wallet (user_id, balance) VALUES (1, 1)")))
				.isInstanceOf(DataAccessException.class)
				.hasMessageContaining("read-only transaction");

		assertThat(writerRowCount()).isZero();
	}

	@Test
	void repositorySave_inReadOnlyTransaction_isRejected() {
		assertThatThrownBy(() -> readOnly().executeWithoutResult(status -> walletJpaRepository.save(newWallet(1L, 1L))))
				.isInstanceOf(DataAccessException.class);

		assertThat(writerRowCount()).isZero();
	}

	@Test
	void bulkJdbcInsert_landsOnPrimary_andReplicates() {
		List<Object[]> rows = LongStream.rangeClosed(1, 10_000).mapToObj(i -> new Object[] { i, i }).toList();

		readWrite().executeWithoutResult(status ->
				jdbcTemplate.batchUpdate("INSERT INTO wallet (user_id, balance) VALUES (?, ?)", rows));

		assertThat(writerRowCount()).isEqualTo(10_000);
		await().atMost(REPLICATION_TIMEOUT).until(() -> readerRowCount() == 10_000);
	}

	@Test
	void concurrentMixedTransactions_onVirtualThreads_eachRouteCorrectly() throws Exception {
		List<Future<Boolean>> results = new ArrayList<>();
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			IntStream.range(0, 400).forEach(i -> results.add(executor.submit(() -> {
				boolean readOnly = i % 2 == 0;
				Boolean onStandby = (readOnly ? readOnly() : readWrite()).execute(status -> onStandby());
				return onStandby == readOnly;
			})));
		}

		for (Future<Boolean> result : results) {
			assertThat(result.get()).isTrue();
		}
	}
}
