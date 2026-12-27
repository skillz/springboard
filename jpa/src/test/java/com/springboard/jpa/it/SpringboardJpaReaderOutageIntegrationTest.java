package com.springboard.jpa.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.net.SocketTimeoutException;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.actuate.endpoint.StatusAggregator;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import lombok.extern.slf4j.Slf4j;

/**
 * What a service sees when its reader is unavailable. Writer and reader are separate containers;
 * the reader is paused (hung host: TCP accepted, no reply) or stopped (connection refused).
 * The reader runs on springboard's defaults (connection-timeout {@value #READER_CONNECTION_TIMEOUT_MS} ms),
 * except its socket timeout, cut to {@value #READER_SOCKET_TIMEOUT_S} s (default 30 s) to keep the test fast.
 */
@Slf4j
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = TestJpaApplication.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SpringboardJpaReaderOutageIntegrationTest {

	/** springboard's default for the reader. */
	private static final long READER_CONNECTION_TIMEOUT_MS = 2_000;
	private static final int READER_SOCKET_TIMEOUT_S = 3;
	/** The reader's health probe is capped at 1 s; the rest is slack for a loaded CI machine. */
	private static final Duration HEALTH_ANSWERS_WITHIN = Duration.ofMillis(1_500);

	@Container
	static final PostgreSQLContainer WRITER = new PostgreSQLContainer("postgres:17-alpine");

	@Container
	static final PostgreSQLContainer READER = new PostgreSQLContainer("postgres:17-alpine");

	@DynamicPropertySource
	static void datasources(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", WRITER::getJdbcUrl);
		registry.add("spring.datasource.username", WRITER::getUsername);
		registry.add("spring.datasource.password", WRITER::getPassword);
		registry.add("springboard.datasource.reader.url", READER::getJdbcUrl);
		registry.add("springboard.datasource.reader.hikari.data-source-properties.socketTimeout", () -> READER_SOCKET_TIMEOUT_S);
	}

	@Autowired
	private WalletJpaRepository walletJpaRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	@Qualifier("dbHealthContributor")
	private CompositeHealthContributor dbHealth;

	@BeforeEach
	void readerSchema() throws SQLException {
		if (!READER.isRunning() || isPaused()) {
			return;
		}
		try (Connection connection = DriverManager.getConnection(READER.getJdbcUrl(), READER.getUsername(), READER.getPassword());
				Statement statement = connection.createStatement()) {
			statement.execute("""
					CREATE TABLE IF NOT EXISTS wallet (
					    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, user_id BIGINT NOT NULL,
					    balance BIGINT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
					    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(), version INTEGER NOT NULL DEFAULT 0)""");
		}
	}

	@AfterEach
	void unpause() {
		if (READER.isRunning() && isPaused()) {
			READER.getDockerClient().unpauseContainerCmd(READER.getContainerId()).exec();
		}
	}

	private boolean isPaused() {
		return Boolean.TRUE.equals(READER.getDockerClient().inspectContainerCmd(READER.getContainerId()).exec()
				.getState().getPaused());
	}

	private void pauseReader() {
		READER.getDockerClient().pauseContainerCmd(READER.getContainerId()).exec();
	}

	private TransactionTemplate readOnly() {
		TransactionTemplate template = new TransactionTemplate(transactionManager);
		template.setReadOnly(true);
		return template;
	}

	private TransactionTemplate readWrite() {
		return new TransactionTemplate(transactionManager);
	}

	private Long readerCount() {
		return readOnly().execute(status -> walletJpaRepository.count());
	}

	private void assertWriterStillServes() {
		walletJpaRepository.save(WalletEntity.builder().userId(1L).balance(10L).build());
		Long onWriter = readWrite().execute(status -> walletJpaRepository.count());
		assertThat(onWriter).isPositive();
	}

	private Status timedReaderHealth() {
		long start = System.nanoTime();
		Status status = ((HealthIndicator) dbHealth.getContributor("reader")).health().getStatus();
		Duration took = Duration.ofNanos(System.nanoTime() - start);
		log.info("Reader health {} after {} ms", status, took.toMillis());
		assertThat(took).as("health must answer before a load balancer's probe times out").isLessThan(HEALTH_ANSWERS_WITHIN);
		return status;
	}

	/** Reader failures surface at the first statement (the connection is fetched lazily), not at begin. */
	private Duration timeFailedRead(String expectedMessage) {
		long start = System.nanoTime();
		assertThatThrownBy(this::readerCount)
				.isInstanceOf(DataAccessResourceFailureException.class)
				.hasMessageContaining(expectedMessage);
		Duration failedAfter = Duration.ofNanos(System.nanoTime() - start);
		log.info("Reader read failed after {} ms", failedAfter.toMillis());
		return failedAfter;
	}

	@Test
	@Order(1)
	void healthyReader_serves() {
		assertThat(readerCount()).isZero();
	}

	@Test
	@Order(2)
	void hungReader_idleConnection_readFailsAfterConnectionTimeout_noFallbackToWriter() {
		assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
			readerCount();
			// Past Hikari's 500 ms alive-bypass window, so the idle connection is validated before reuse.
			sleepQuietly(Duration.ofSeconds(1));
			pauseReader();

			Duration failedAfter = timeFailedRead("reader - Connection is not available");

			// The dead idle connections are validated within 1 s each, inside the 2 s connection-timeout;
			// at Hikari's 5 s validation default this read took 5 s.
			assertThat(failedAfter).isBetween(Duration.ofMillis(READER_CONNECTION_TIMEOUT_MS - 200),
					Duration.ofMillis(READER_CONNECTION_TIMEOUT_MS + 1_000));
			assertThat(timedReaderHealth()).isEqualTo(Status.UNKNOWN);
			assertWriterStillServes();
		});
	}

	@Test
	@Order(3)
	void hungReader_statementOnConnectionInUse_failsAfterSocketTimeout() {
		assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
			long[] startedWaiting = new long[1];
			assertThatThrownBy(() -> readOnly().execute(status -> {
				jdbcTemplate.queryForObject("select 1", Integer.class);
				pauseReader();
				startedWaiting[0] = System.nanoTime();
				return jdbcTemplate.queryForObject("select count(*) from wallet", Long.class);
			}))
					.isInstanceOf(DataAccessResourceFailureException.class)
					.hasRootCauseInstanceOf(SocketTimeoutException.class);
			Duration failedAfter = Duration.ofNanos(System.nanoTime() - startedWaiting[0]);
			log.info("In-use reader statement failed after {} ms", failedAfter.toMillis());

			assertThat(failedAfter).isBetween(Duration.ofSeconds(READER_SOCKET_TIMEOUT_S).minusMillis(200), Duration.ofSeconds(10));
			assertWriterStillServes();

			READER.getDockerClient().unpauseContainerCmd(READER.getContainerId()).exec();
			assertThat(readerCount()).isNotNull();
		});
	}

	@Test
	@Order(4)
	void hungReader_recovers_onceItAnswersAgain() {
		assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
			sleepQuietly(Duration.ofSeconds(1));
			pauseReader();
			assertThatThrownBy(this::readerCount).isInstanceOf(DataAccessResourceFailureException.class);

			READER.getDockerClient().unpauseContainerCmd(READER.getContainerId()).exec();

			assertThat(readerCount()).isNotNull();
		});
	}

	@Test
	@Order(5)
	void stoppedReader_readsFail_noFallbackToWriter_writesUnaffected() {
		assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
			readerCount();
			READER.stop();

			// The just-used connection is handed out without validation and fails on its dead socket.
			// Depending on timing that's an I/O error or the server's FATAL shutdown notice, so Spring
			// translates it to different DataAccessException subtypes.
			long start = System.nanoTime();
			assertThatThrownBy(this::readerCount).isInstanceOf(DataAccessException.class);
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));

			// Idle connections fail validation and are evicted; new ones are refused until connection-timeout.
			sleepQuietly(Duration.ofSeconds(1));
			Duration noConnection = timeFailedRead("reader - Connection is not available");
			assertThat(noConnection).isBetween(Duration.ofMillis(READER_CONNECTION_TIMEOUT_MS - 200),
					Duration.ofMillis(READER_CONNECTION_TIMEOUT_MS + 1_000));

			assertWriterStillServes();
			Long viaNoTransaction = jdbcTemplate.queryForObject("select count(*) from wallet", Long.class);
			assertThat(viaNoTransaction).isPositive();

			Status writer = ((HealthIndicator) dbHealth.getContributor("writer")).health().getStatus();
			Status reader = timedReaderHealth();
			assertThat(writer).isEqualTo(Status.UP);
			assertThat(reader).isEqualTo(Status.UNKNOWN);
			assertThat(StatusAggregator.getDefault().getAggregateStatus(writer, reader))
					.as("a reader outage must not take the app out of the load balancer")
					.isEqualTo(Status.UP);
		});
	}

	void sleepQuietly(Duration duration) {
		try {
			Thread.sleep(duration);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
