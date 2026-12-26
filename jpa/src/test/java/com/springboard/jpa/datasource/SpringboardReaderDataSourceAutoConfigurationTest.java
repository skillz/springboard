package com.springboard.jpa.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

import com.zaxxer.hikari.HikariDataSource;

class SpringboardReaderDataSourceAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(
					SpringboardReaderDataSourceAutoConfiguration.class, DataSourceAutoConfiguration.class))
			.withPropertyValues(
					"spring.datasource.url=jdbc:postgresql://writer.internal:5432/app",
					"spring.datasource.username=app",
					"spring.datasource.password=secret",
					"spring.datasource.hikari.maximum-pool-size=20",
					"spring.datasource.hikari.keepalive-time=120000",
					"spring.datasource.hikari.data-source-properties.reWriteBatchedInserts=true",
					// The hosts don't exist: start the reader pool without the one-off startup check.
					"springboard.datasource.reader.hikari.initialization-fail-timeout=-1");

	@Test
	void withoutReaderUrl_springBootsDataSourceIsUntouched() {
		runner.run(context -> {
			assertThat(context).doesNotHaveBean("writerDataSource").doesNotHaveBean("readerDataSource");
			assertThat(context.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
		});
	}

	@Test
	void withEmptyReaderUrl_springBootsDataSourceIsUntouched() {
		runner.withPropertyValues("springboard.datasource.reader.url=").run(context -> {
			assertThat(context).hasNotFailed().doesNotHaveBean("writerDataSource").doesNotHaveBean("readerDataSource");
			assertThat(context.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
		});
	}

	@Test
	void withWhitespaceReaderUrl_springBootsDataSourceIsUntouched() {
		runner.withPropertyValues("springboard.datasource.reader.url=   ").run(context -> {
			assertThat(context).hasNotFailed().doesNotHaveBean("readerDataSource");
			assertThat(context.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
		});
	}

	@Test
	void withUnsetPlaceholderReaderUrl_springBootsDataSourceIsUntouched() {
		runner.withPropertyValues("springboard.datasource.reader.url=${SPRINGBOARD_TEST_UNSET_READER_URL:}")
				.run(context -> {
					assertThat(context).hasNotFailed().doesNotHaveBean("readerDataSource");
					assertThat(context.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
				});
	}

	@Test
	void withPlaceholderReaderUrl_routesWhenTheVariableIsSet() {
		runner.withPropertyValues(
				"springboard.test.reader-url=jdbc:postgresql://reader.internal:5432/app",
				"springboard.datasource.reader.url=${springboard.test.reader-url:}")
				.run(context -> {
					assertThat(context.getBean(DataSource.class)).isInstanceOf(LazyConnectionDataSourceProxy.class);
					assertThat(context.getBean("readerDataSource", HikariDataSource.class).getJdbcUrl())
							.isEqualTo("jdbc:postgresql://reader.internal:5432/app");
				});
	}

	@Test
	void withReaderUrl_primaryDataSourceRoutesBetweenWriterAndReader() {
		runner.withPropertyValues("springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app")
				.run(context -> {
					assertThat(context.getBean(DataSource.class)).isInstanceOf(LazyConnectionDataSourceProxy.class);
					LazyConnectionDataSourceProxy primary = context.getBean(LazyConnectionDataSourceProxy.class);
					assertThat(primary.getTargetDataSource()).isInstanceOf(ReadWriteRoutingDataSource.class);

					HikariDataSource writer = context.getBean("writerDataSource", HikariDataSource.class);
					assertThat(writer.getJdbcUrl()).isEqualTo("jdbc:postgresql://writer.internal:5432/app");
					assertThat(writer.getMaximumPoolSize()).isEqualTo(20);
				});
	}

	@Test
	void reader_inheritsWriterCredentialsAndPoolSettings() {
		runner.withPropertyValues("springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app")
				.run(context -> {
					HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
					assertThat(reader.getJdbcUrl()).isEqualTo("jdbc:postgresql://reader.internal:5432/app");
					assertThat(reader.getUsername()).isEqualTo("app");
					assertThat(reader.getPassword()).isEqualTo("secret");
					assertThat(reader.getMaximumPoolSize()).isEqualTo(20);
					assertThat(reader.getKeepaliveTime()).isEqualTo(120_000L);
					assertThat(reader.getDataSourceProperties()).containsEntry("reWriteBatchedInserts", "true");
					assertThat(reader.getPoolName()).isEqualTo(SpringboardReaderDataSourceAutoConfiguration.READER_POOL_NAME);
				});
	}

	@Test
	void reader_getsHikariDefaults_whenWriterPoolSizeIsUnset() {
		new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(
						SpringboardReaderDataSourceAutoConfiguration.class, DataSourceAutoConfiguration.class))
				.withPropertyValues(
						"spring.datasource.url=jdbc:postgresql://writer.internal:5432/app",
						"springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app",
						"springboard.datasource.reader.hikari.initialization-fail-timeout=-1")
				.run(context -> {
					assertThat(context).hasNotFailed();
					HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
					assertThat(reader.getMaximumPoolSize()).isEqualTo(10);
					assertThat(reader.getMinimumIdle()).isEqualTo(10);
				});
	}

	@Test
	void reader_inheritsTheWritersConnectionBehaviour_notJustPoolSizes() {
		runner.withPropertyValues(
				"springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app",
				"spring.datasource.hikari.auto-commit=false",
				"spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
				"spring.datasource.hikari.schema=wallet",
				"spring.datasource.hikari.connection-init-sql=SET statement_timeout = 5000",
				"spring.datasource.hikari.isolate-internal-queries=true")
				.run(context -> {
					HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
					assertThat(reader.isAutoCommit()).isFalse();
					assertThat(reader.getTransactionIsolation()).isEqualTo("TRANSACTION_REPEATABLE_READ");
					assertThat(reader.getSchema()).isEqualTo("wallet");
					assertThat(reader.getConnectionInitSql()).isEqualTo("SET statement_timeout = 5000");
					assertThat(reader.isIsolateInternalQueries()).isTrue();
				});
	}

	@Test
	void unreachableReaderAtStartup_logsAWarning_andTheAppStillStarts() {
		List<String> warnings = new CopyOnWriteArrayList<>();
		String loggerName = SpringboardReaderDataSourceAutoConfiguration.class.getName();
		LoggerContext logging = (LoggerContext) LogManager.getContext(false);
		AbstractAppender capture = new AbstractAppender("capture", null, null, true, Property.EMPTY_ARRAY) {
			@Override
			public void append(LogEvent event) {
				warnings.add(event.getMessage().getFormattedMessage());
			}
		};
		capture.start();
		LoggerConfig loggerConfig = new LoggerConfig(loggerName, Level.WARN, false);
		loggerConfig.addAppender(capture, Level.WARN, null);
		logging.getConfiguration().addLogger(loggerName, loggerConfig);
		logging.updateLoggers();
		try {
			runner.withPropertyValues(
					"springboard.datasource.reader.url=jdbc:postgresql://reader.invalid:5432/app",
					"springboard.datasource.reader.hikari.initialization-fail-timeout=1")
					.run(context -> {
						assertThat(context).hasNotFailed();
						HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
						assertThat(reader.getHikariPoolMXBean()).as("reader pool started at startup").isNotNull();
						Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(warnings)
								.anyMatch(message -> message.startsWith("Reader database unreachable at startup")));
					});
		} finally {
			logging.getConfiguration().removeLogger(loggerName);
			logging.updateLoggers();
			capture.stop();
		}
	}

	@Test
	void reader_ownCredentialsAndPoolOverridesWin() {
		runner.withPropertyValues(
				"springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app",
				"springboard.datasource.reader.username=readonly",
				"springboard.datasource.reader.password=ro-secret",
				"springboard.datasource.reader.hikari.maximum-pool-size=40",
				"springboard.datasource.reader.hikari.pool-name=replica")
				.run(context -> {
					HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
					assertThat(reader.getUsername()).isEqualTo("readonly");
					assertThat(reader.getPassword()).isEqualTo("ro-secret");
					assertThat(reader.getMaximumPoolSize()).isEqualTo(40);
					assertThat(reader.getPoolName()).isEqualTo("replica");
					assertThat(context.getBean("writerDataSource", HikariDataSource.class).getMaximumPoolSize())
							.isEqualTo(20);
				});
	}

	@Test
	void readerDataSourceProperty_addsToTheCopiedWriterOnes_andLeavesTheWriterAlone() {
		runner.withPropertyValues(
				"springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app",
				"springboard.datasource.reader.hikari.data-source-properties.socketTimeout=30")
				.run(context -> {
					HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
					HikariDataSource writer = context.getBean("writerDataSource", HikariDataSource.class);
					assertThat(reader.getDataSourceProperties())
							.containsEntry("socketTimeout", "30")
							.containsEntry("reWriteBatchedInserts", "true");
					assertThat(writer.getDataSourceProperties()).doesNotContainKey("socketTimeout");
				});
	}

	@Test
	void writer_usesConnectionDetails_overSpringDatasourceProperties() {
		JdbcConnectionDetails details = new JdbcConnectionDetails() {
			@Override
			public String getUsername() {
				return "container-user";
			}

			@Override
			public String getPassword() {
				return "container-secret";
			}

			@Override
			public String getJdbcUrl() {
				return "jdbc:postgresql://container:5432/test";
			}
		};
		runner.withPropertyValues("springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app")
				.withBean(JdbcConnectionDetails.class, () -> details)
				.run(context -> {
					HikariDataSource writer = context.getBean("writerDataSource", HikariDataSource.class);
					assertThat(writer.getJdbcUrl()).isEqualTo("jdbc:postgresql://container:5432/test");
					assertThat(writer.getUsername()).isEqualTo("container-user");
					assertThat(writer.getMaximumPoolSize()).isEqualTo(20);
					HikariDataSource reader = context.getBean("readerDataSource", HikariDataSource.class);
					assertThat(reader.getUsername()).isEqualTo("container-user");
				});
	}

	@Test
	void serviceDataSourceWins() {
		DataSource own = mock(DataSource.class);
		runner.withPropertyValues("springboard.datasource.reader.url=jdbc:postgresql://reader.internal:5432/app")
				.withBean(DataSource.class, () -> own)
				.run(context -> {
					assertThat(context).doesNotHaveBean("writerDataSource").doesNotHaveBean("readerDataSource");
					assertThat(context.getBean(DataSource.class)).isSameAs(own);
				});
	}
}
