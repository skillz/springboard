package com.springboard.jpa.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.SocketTimeoutException;
import java.sql.Connection;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The writer's socket timeout stops a statement that gets no answer, but never a migration. The
 * timeout is cut from 5 min to 1 s, and a migration sleeps 2 s: the app starts only if Flyway ran
 * without the timeout.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = TestJpaApplication.class)
class SpringboardJpaSocketTimeoutIntegrationTest {

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

	@DynamicPropertySource
	static void datasource(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.hikari.data-source-properties.socketTimeout", () -> 1);
		registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/slow-migration");
	}

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Test
	void migrationLongerThanTheSocketTimeout_ran() {
		Integer applied = jdbcTemplate.queryForObject(
				"select count(*) from flyway_schema_history where version = '2' and success", Integer.class);

		assertThat(applied).isEqualTo(1);
	}

	@Test
	void writerStatementLongerThanTheSocketTimeout_fails() {
		assertThatThrownBy(() -> jdbcTemplate.execute("select pg_sleep(2)"))
				.isInstanceOf(DataAccessResourceFailureException.class)
				.hasRootCauseInstanceOf(SocketTimeoutException.class);
	}

	@Test
	void writerConnection_backInThePool_keepsTheSocketTimeout_afterFlywayUsedIt() {
		Integer networkTimeout = jdbcTemplate.execute((ConnectionCallback<Integer>) Connection::getNetworkTimeout);

		assertThat(networkTimeout).isEqualTo(1_000);
	}
}
