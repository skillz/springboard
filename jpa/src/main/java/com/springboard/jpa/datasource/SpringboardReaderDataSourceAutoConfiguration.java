package com.springboard.jpa.datasource;

import java.util.Properties;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

import com.zaxxer.hikari.HikariDataSource;

/**
 * Reader/writer routing, on only when {@code springboard.datasource.reader.url} is set and the
 * service declares no {@code DataSource} of its own; otherwise Spring Boot's datasource is left untouched.
 *
 * <p>Builds the writer pool as Spring Boot would ({@code JdbcConnectionDetails} if a bean exists, else
 * {@code spring.datasource.*}, plus {@code spring.datasource.hikari.*}), a reader pool that inherits the writer's credentials and
 * pool settings, and a primary {@code dataSource} that routes read-only transactions to the reader.
 * Flyway and every read-write transaction use the writer.
 */
@AutoConfiguration(before = DataSourceAutoConfiguration.class)
@ConditionalOnClass(HikariDataSource.class)
@ConditionalOnMissingBean(DataSource.class)
@ConditionalOnProperty(prefix = ReaderDataSourceConfig.PREFIX, name = "url")
@EnableConfigurationProperties({ DataSourceProperties.class, ReaderDataSourceConfig.class })
public class SpringboardReaderDataSourceAutoConfiguration {

	static final String READER_POOL_NAME = "reader";

	/**
	 * Connection details win over {@code spring.datasource.*} as in Spring Boot's own datasource, so a
	 * Testcontainers {@code @ServiceConnection} or Docker Compose service reaches this pool too, not
	 * only Flyway.
	 */
	@Bean
	@ConfigurationProperties("spring.datasource.hikari")
	public HikariDataSource writerDataSource(DataSourceProperties properties,
			ObjectProvider<JdbcConnectionDetails> connectionDetails) {
		JdbcConnectionDetails details = connectionDetails.getIfAvailable();
		DataSourceBuilder<?> builder = details == null ? properties.initializeDataSourceBuilder()
				: DataSourceBuilder.create(properties.getClassLoader())
						.url(details.getJdbcUrl())
						.username(details.getUsername())
						.password(details.getPassword())
						.driverClassName(details.getDriverClassName());
		return builder.type(HikariDataSource.class).build();
	}

	/** Copies the writer's settings first; {@code springboard.datasource.reader.hikari.*} is bound on top. */
	@Bean
	@ConfigurationProperties(ReaderDataSourceConfig.PREFIX + ".hikari")
	public HikariDataSource readerDataSource(@Qualifier("writerDataSource") HikariDataSource writer,
			ReaderDataSourceConfig config) {
		HikariDataSource reader = new HikariDataSource();
		reader.setJdbcUrl(config.getUrl());
		reader.setUsername(config.getUsername() != null ? config.getUsername() : writer.getUsername());
		reader.setPassword(config.getPassword() != null ? config.getPassword() : writer.getPassword());
		if (writer.getDriverClassName() != null) {
			reader.setDriverClassName(writer.getDriverClassName());
		}
		reader.setPoolName(READER_POOL_NAME);
		// Hikari keeps -1 for an unset pool size until the pool starts; copy only what the writer set.
		if (writer.getMaximumPoolSize() > 0) {
			reader.setMaximumPoolSize(writer.getMaximumPoolSize());
		}
		if (writer.getMinimumIdle() >= 0) {
			reader.setMinimumIdle(writer.getMinimumIdle());
		}
		reader.setConnectionTimeout(writer.getConnectionTimeout());
		reader.setValidationTimeout(writer.getValidationTimeout());
		reader.setIdleTimeout(writer.getIdleTimeout());
		reader.setMaxLifetime(writer.getMaxLifetime());
		reader.setKeepaliveTime(writer.getKeepaliveTime());
		reader.setLeakDetectionThreshold(writer.getLeakDetectionThreshold());
		Properties driverProperties = new Properties();
		driverProperties.putAll(writer.getDataSourceProperties());
		reader.setDataSourceProperties(driverProperties);
		return reader;
	}

	@Bean
	@Primary
	public DataSource dataSource(@Qualifier("writerDataSource") DataSource writer,
			@Qualifier("readerDataSource") DataSource reader) {
		return new LazyConnectionDataSourceProxy(new ReadWriteRoutingDataSource(writer, reader));
	}
}
