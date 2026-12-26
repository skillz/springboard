package com.springboard.jpa.it;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A service that turns auto-commit off on its pool ({@code spring.datasource.hikari.auto-commit=false},
 * a common Hibernate tuning). The reader pool must inherit it: otherwise reader connections stay in
 * auto-commit mode and every read-only transaction fails at commit.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = TestJpaApplication.class)
class SpringboardJpaAutoCommitOffIntegrationTest {

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
			.withInitScript("init-replica.sql");

	@DynamicPropertySource
	static void datasources(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.datasource.hikari.auto-commit", () -> "false");
		registry.add("springboard.datasource.reader.url",
				() -> POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/replica"));
	}

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Test
	void readOnlyTransaction_commitsOnTheReader() {
		TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
		readOnly.setReadOnly(true);

		String database = readOnly.execute(status -> jdbcTemplate.queryForObject("select current_database()", String.class));

		assertThat(database).isEqualTo("replica");
	}

	@Test
	void readWriteTransaction_commitsOnTheWriter() {
		TransactionTemplate readWrite = new TransactionTemplate(transactionManager);

		String database = readWrite.execute(status -> jdbcTemplate.queryForObject("select current_database()", String.class));

		assertThat(database).isEqualTo(POSTGRES.getDatabaseName());
	}
}
