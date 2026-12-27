package com.springboard.jpa.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.HealthContributors;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;

/**
 * Real Postgres in Docker; skipped where Docker is absent. The "reader" is a second database in
 * the same container that Flyway never touches, so {@code current_database()} and the rows a read
 * returns show where it was routed. Real streaming replication is covered by
 * {@link SpringboardJpaLocalStackIntegrationTest}.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = TestJpaApplication.class)
class SpringboardJpaIntegrationTest {

	private static final String REPLICA_DB = "replica";
	private static final long REPLICA_ONLY_BALANCE = 999L;

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
			.withInitScript("init-replica.sql");

	@DynamicPropertySource
	static void datasources(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("springboard.datasource.reader.url", SpringboardJpaIntegrationTest::replicaUrl);
	}

	static String replicaUrl() {
		return POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + REPLICA_DB);
	}

	@Autowired
	private WalletJpaRepository walletJpaRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private DataSource dataSource;

	@Autowired
	@Qualifier("writerDataSource")
	private HikariDataSource writerDataSource;

	@Autowired
	@Qualifier("readerDataSource")
	private HikariDataSource readerDataSource;

	@Autowired
	private MeterRegistry meterRegistry;

	@Autowired
	private Environment environment;

	@Autowired
	private ApplicationContext applicationContext;

	@Autowired
	private EntityManagerFactory entityManagerFactory;

	@BeforeEach
	void resetDatabases() throws SQLException {
		walletJpaRepository.deleteAllInBatch();
		try (Connection replica = DriverManager.getConnection(replicaUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
				Statement statement = replica.createStatement()) {
			statement.execute("""
					CREATE TABLE IF NOT EXISTS wallet (
					    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, user_id BIGINT NOT NULL,
					    balance BIGINT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
					    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(), version INTEGER NOT NULL DEFAULT 0)""");
			statement.execute("TRUNCATE wallet");
			statement.execute("INSERT INTO wallet (user_id, balance) VALUES (1, " + REPLICA_ONLY_BALANCE + ")");
		}
	}

	private TransactionTemplate readOnly() {
		TransactionTemplate template = new TransactionTemplate(transactionManager);
		template.setReadOnly(true);
		return template;
	}

	private TransactionTemplate readWrite() {
		return new TransactionTemplate(transactionManager);
	}

	private String currentDatabase() {
		return jdbcTemplate.queryForObject("select current_database()", String.class);
	}

	private long writerRowCount() {
		Long count = readWrite().execute(status -> walletJpaRepository.count());
		return count;
	}

	private WalletEntity newWallet(long userId, long balance) {
		return WalletEntity.builder().userId(userId).balance(balance).build();
	}

	// --- wiring and defaults

	@Test
	void primaryDataSource_isTheRoutingProxy_overTwoNamedPools() {
		assertThat(dataSource).isInstanceOf(LazyConnectionDataSourceProxy.class);
		assertThat(writerDataSource.getJdbcUrl()).isEqualTo(POSTGRES.getJdbcUrl());
		assertThat(readerDataSource.getJdbcUrl()).isEqualTo(replicaUrl());
		assertThat(readerDataSource.getPoolName()).isEqualTo("reader");
		assertThat(readerDataSource.getUsername()).isEqualTo(POSTGRES.getUsername());
	}

	@Test
	void jpaDefaults_areInEffect() {
		assertThat(environment.getProperty("spring.jpa.open-in-view", Boolean.class)).isFalse();
		assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
		assertThat(writerDataSource.getKeepaliveTime()).isEqualTo(120_000L);
		assertThat(writerDataSource.getLeakDetectionThreshold()).isZero();
		assertThat(readerDataSource.getKeepaliveTime()).isEqualTo(120_000L);
		assertThat(writerDataSource.getConnectionTimeout()).isEqualTo(5_000L);
		assertThat(readerDataSource.getConnectionTimeout()).isEqualTo(2_000L);
		assertThat(readerDataSource.getValidationTimeout()).isEqualTo(1_000L);
		assertThat(writerDataSource.getDataSourceProperties()).containsEntry("socketTimeout", "300");
		assertThat(readerDataSource.getDataSourceProperties()).containsEntry("socketTimeout", "30");
		assertThat(entityManagerFactory.getProperties())
				.containsEntry("hibernate.query.fail_on_pagination_over_collection_fetch", "true")
				.containsEntry("hibernate.query.in_clause_parameter_padding", "true");
	}

	@Test
	void flyway_migratesTheWriterOnly() {
		String historyTable = "select count(*) from information_schema.tables where table_name = 'flyway_schema_history'";
		Integer onWriter = readWrite().execute(status -> jdbcTemplate.queryForObject(historyTable, Integer.class));
		Integer onReader = readOnly().execute(status -> jdbcTemplate.queryForObject(historyTable, Integer.class));

		assertThat(onWriter).isEqualTo(1);
		assertThat(onReader).isZero();
	}

	@Test
	void readerConnections_cancelStatementsAfter25s_writerConnectionsNever() {
		String onReader = readOnly().execute(status -> jdbcTemplate.queryForObject("show statement_timeout", String.class));
		String onWriter = readWrite().execute(status -> jdbcTemplate.queryForObject("show statement_timeout", String.class));

		assertThat(onReader).isEqualTo("25s");
		assertThat(onWriter).isEqualTo("0");
	}

	@Test
	void dbHealth_probesEachPoolOnce_underItsOwnName() {
		CompositeHealthContributor db = applicationContext.getBean("dbHealthContributor", CompositeHealthContributor.class);

		assertThat(db.stream().map(HealthContributors.Entry::name)).containsExactlyInAnyOrder("writer", "reader");
		assertThat(((HealthIndicator) db.getContributor("writer")).health().getStatus()).isEqualTo(Status.UP);
		assertThat(((HealthIndicator) db.getContributor("reader")).health().getStatus()).isEqualTo(Status.UP);
	}

	@Test
	void poolGauges_areReportedPerPool_notAgainForTheRoutingProxy() {
		assertThat(meterRegistry.find("jdbc.connections.max").gauges())
				.extracting(gauge -> gauge.getId().getTag("name"))
				.containsExactlyInAnyOrder("writer", "reader");
	}

	@Test
	void bothPools_publishHikariMetrics() {
		readOnly().execute(status -> walletJpaRepository.count());
		readWrite().execute(status -> walletJpaRepository.count());

		assertThat(meterRegistry.find("hikaricp.connections.acquire").tag("pool", "reader").timer()).isNotNull();
		assertThat(meterRegistry.find("hikaricp.connections.acquire").tag("pool", writerDataSource.getPoolName()).timer())
				.isNotNull();
	}

	// --- routing

	@Test
	void readOnlyTransaction_readsFromReader_readWriteFromWriter() {
		walletJpaRepository.save(newWallet(1L, 100L));

		List<WalletEntity> fromReader = readOnly().execute(status -> walletJpaRepository.findAll());
		List<WalletEntity> fromWriter = readWrite().execute(status -> walletJpaRepository.findAll());

		assertThat(fromReader).extracting(WalletEntity::getBalance).containsExactly(REPLICA_ONLY_BALANCE);
		assertThat(fromWriter).extracting(WalletEntity::getBalance).containsExactly(100L);
	}

	@Test
	void jdbcTemplate_followsTheSameRouting() {
		String readOnlyDatabase = readOnly().execute(status -> currentDatabase());
		String readWriteDatabase = readWrite().execute(status -> currentDatabase());

		assertThat(readOnlyDatabase).isEqualTo(REPLICA_DB);
		assertThat(readWriteDatabase).isEqualTo(POSTGRES.getDatabaseName());
	}

	@Test
	void noTransaction_jdbcGoesToWriter() {
		assertThat(currentDatabase()).isEqualTo(POSTGRES.getDatabaseName());
	}

	@Test
	void repositoryReadOutsideTransaction_goesToReader() {
		walletJpaRepository.save(newWallet(1L, 100L));

		assertThat(walletJpaRepository.findAll()).extracting(WalletEntity::getBalance)
				.containsExactly(REPLICA_ONLY_BALANCE);
	}

	@Test
	void readOnlyJoiningReadWriteTransaction_staysOnWriter() {
		TransactionTemplate innerReadOnly = readOnly();

		String database = readWrite().execute(outer -> innerReadOnly.execute(inner -> currentDatabase()));

		assertThat(database).isEqualTo(POSTGRES.getDatabaseName());
	}

	@Test
	void readWriteServiceMethod_seesItsOwnWrite_throughRepositoryReads() {
		List<Long> balances = readWrite().execute(status -> {
			walletJpaRepository.save(newWallet(3L, 300L));
			return walletJpaRepository.findAll().stream().map(WalletEntity::getBalance).toList();
		});

		assertThat(balances).containsExactly(300L);
	}

	@Test
	void requiresNewReadOnly_insideReadWrite_goesToReader() {
		TransactionTemplate requiresNewReadOnly = readOnly();
		requiresNewReadOnly.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

		List<String> databases = readWrite().execute(outer -> List.of(
				currentDatabase(),
				requiresNewReadOnly.execute(inner -> currentDatabase()),
				currentDatabase()));

		assertThat(databases).containsExactly(POSTGRES.getDatabaseName(), REPLICA_DB, POSTGRES.getDatabaseName());
	}

	@Test
	void concurrentMixedTransactions_onVirtualThreads_eachRouteCorrectly() throws Exception {
		List<Future<Boolean>> results = new ArrayList<>();
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			IntStream.range(0, 400).forEach(i -> results.add(executor.submit(() -> {
				boolean readOnly = i % 2 == 0;
				String database = (readOnly ? readOnly() : readWrite()).execute(status -> currentDatabase());
				return database.equals(readOnly ? REPLICA_DB : POSTGRES.getDatabaseName());
			})));
		}

		for (Future<Boolean> result : results) {
			assertThat(result.get()).isTrue();
		}
		assertThat(writerDataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
		assertThat(readerDataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
	}

	// --- BaseJpaEntity and transactions

	@Test
	void baseEntity_fillsIdTimestampsAndVersion_andBumpsVersionOnUpdate() {
		WalletEntity saved = walletJpaRepository.save(newWallet(2L, 50L));

		assertThat(saved.getId()).isNotNull();
		assertThat(saved.getCreatedAt()).isNotNull();
		assertThat(saved.getUpdatedAt()).isNotNull();
		assertThat(saved.getVersion()).isZero();

		saved.setBalance(75L);
		WalletEntity updated = walletJpaRepository.saveAndFlush(saved);

		assertThat(updated.getVersion()).isEqualTo(1);
		assertThat(updated.getUpdatedAt()).isAfterOrEqualTo(updated.getCreatedAt());
	}

	@Test
	void timestamps_roundTripInUtc_toTheMicrosecond() {
		WalletEntity saved = walletJpaRepository.save(newWallet(2L, 50L));

		WalletEntity reloaded = readWrite().execute(status -> walletJpaRepository.findById(saved.getId()).orElseThrow());
		String storedZone = readWrite().execute(status -> jdbcTemplate.queryForObject(
				"select to_char(created_at at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US') from wallet where id = ?",
				String.class, saved.getId()));

		assertThat(reloaded.getCreatedAt()).isEqualTo(saved.getCreatedAt().truncatedTo(ChronoUnit.MICROS));
		assertThat(storedZone + "Z").isEqualTo(reloaded.getCreatedAt().toString().replaceAll("(\\.\\d{6})\\d*Z", "$1Z"));
	}

	@Test
	void staleUpdate_failsWithOptimisticLock() {
		Long id = walletJpaRepository.save(newWallet(4L, 10L)).getId();
		WalletEntity first = readWrite().execute(status -> walletJpaRepository.findById(id).orElseThrow());
		WalletEntity second = readWrite().execute(status -> walletJpaRepository.findById(id).orElseThrow());

		first.setBalance(20L);
		walletJpaRepository.saveAndFlush(first);
		second.setBalance(30L);

		assertThatThrownBy(() -> walletJpaRepository.saveAndFlush(second))
				.isInstanceOf(ObjectOptimisticLockingFailureException.class);
		WalletEntity current = readWrite().execute(status -> walletJpaRepository.findById(id).orElseThrow());
		assertThat(current.getBalance()).isEqualTo(20L);
		assertThat(current.getVersion()).isEqualTo(1);
	}

	@Test
	void rolledBackTransaction_leavesNoRows() {
		readWrite().executeWithoutResult(status -> {
			walletJpaRepository.save(newWallet(5L, 10L));
			jdbcTemplate.update("INSERT INTO wallet (user_id, balance) VALUES (6, 20)");
			status.setRollbackOnly();
		});

		assertThat(writerRowCount()).isZero();
	}

	@Test
	void exceptionInTransaction_rollsBack() {
		assertThatThrownBy(() -> readWrite().executeWithoutResult(status -> {
			walletJpaRepository.save(newWallet(5L, 10L));
			throw new IllegalStateException("boom");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(writerRowCount()).isZero();
	}

	// --- bulk writes

	@Test
	void jdbcBatchInsert_usesColumnDefaults_andIsReadableThroughJpa() {
		List<Object[]> rows = LongStream.rangeClosed(1, 1_000).mapToObj(i -> new Object[] { i, i * 10 }).toList();

		jdbcTemplate.batchUpdate("INSERT INTO wallet (user_id, balance) VALUES (?, ?)", rows);

		// Spring Data's own reads are readOnly transactions, which go to the reader; read the writer.
		List<WalletEntity> written = readWrite().execute(status -> walletJpaRepository.findAll());
		assertThat(written).hasSize(1_000);
		assertThat(written).allSatisfy(wallet -> {
			assertThat(wallet.getId()).isNotNull();
			assertThat(wallet.getCreatedAt()).isNotNull();
			assertThat(wallet.getUpdatedAt()).isNotNull();
			assertThat(wallet.getVersion()).isZero();
		});
	}

	@Test
	void jdbcBatchInsert_insideTransaction_isAtomic() {
		List<Object[]> rows = new ArrayList<>(LongStream.rangeClosed(1, 99).mapToObj(i -> new Object[] { i, i }).toList());
		rows.add(new Object[] { 100L, null });

		assertThatThrownBy(() -> readWrite().executeWithoutResult(status ->
				jdbcTemplate.batchUpdate("INSERT INTO wallet (user_id, balance) VALUES (?, ?)", rows)))
				.isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

		assertThat(writerRowCount()).isZero();
	}

	@Test
	void bulkInsertedRows_canBeUpdatedThroughJpa_withVersioning() {
		jdbcTemplate.update("INSERT INTO wallet (user_id, balance) VALUES (7, 70)");
		WalletEntity wallet = readWrite().execute(status -> walletJpaRepository.findAll().getFirst());

		wallet.setBalance(71L);
		WalletEntity updated = walletJpaRepository.saveAndFlush(wallet);

		assertThat(updated.getVersion()).isEqualTo(1);
		assertThat(updated.getUpdatedAt()).isAfter(updated.getCreatedAt());
	}
}
