package com.springboard.jpa.datasource;

import java.util.Map;

import javax.sql.DataSource;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.jdbc.health.DataSourceHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;

import io.micrometer.core.instrument.config.MeterFilter;

import lombok.extern.slf4j.Slf4j;

/**
 * Reader/writer routing, on only when {@code springboard.datasource.reader.url} is set (and not blank) and the
 * service declares no {@code DataSource} of its own; otherwise Spring Boot's datasource is left untouched.
 *
 * <p>Builds the writer pool as Spring Boot would ({@code JdbcConnectionDetails} if a bean exists, else
 * {@code spring.datasource.*}, plus {@code spring.datasource.hikari.*}), a reader pool with the writer's credentials and
 * Hikari settings, and a primary {@code dataSource} that routes read-only transactions to the reader.
 * Flyway and every read-write transaction use the writer.
 */
@Slf4j
@AutoConfiguration(before = DataSourceAutoConfiguration.class)
@ConditionalOnClass(HikariDataSource.class)
@ConditionalOnMissingBean(DataSource.class)
@Conditional(OnReaderUrlCondition.class)
@EnableConfigurationProperties({ DataSourceProperties.class, ReaderDataSourceConfig.class })
public class SpringboardReaderDataSourceAutoConfiguration {

	static final String READER_POOL_NAME = "reader";
	/** Spring Boot's pool-metrics {@code name} tag for the bean called {@code dataSource}: the routing proxy. */
	static final String ROUTING_POOL_METRICS_NAME = "dataSource";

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

	/**
	 * The reader pool: the same {@code spring.datasource.hikari.*} settings as the writer (auto-commit,
	 * isolation, schema, init SQL, timeouts, pool size, driver properties, …), then
	 * {@code springboard.datasource.reader.hikari.*} on top. Credentials and driver default to the
	 * writer's. Bound into its own config rather than copied from the writer pool, so the reader's
	 * driver properties never leak into the writer's.
	 *
	 * <p>Started here, at startup, so a wrong URL or password shows in the startup log and no read
	 * waits on a lazy pool start. If the reader is unreachable then, the app still starts: the pool
	 * is started without a connection and keeps retrying, and reads fail until the reader is back.
	 */
	@Bean
	public HikariDataSource readerDataSource(@Qualifier("writerDataSource") HikariDataSource writer,
			ReaderDataSourceConfig config, Environment environment) {
		HikariConfig reader = new HikariConfig();
		Binder binder = Binder.get(environment);
		binder.bind("spring.datasource.hikari", Bindable.ofInstance(reader));
		binder.bind(ReaderDataSourceConfig.PREFIX + ".hikari", Bindable.ofInstance(reader));
		reader.setJdbcUrl(config.getUrl());
		reader.setUsername(config.getUsername() != null ? config.getUsername() : writer.getUsername());
		reader.setPassword(config.getPassword() != null ? config.getPassword() : writer.getPassword());
		if (writer.getDriverClassName() != null) {
			reader.setDriverClassName(writer.getDriverClassName());
		}
		if (reader.getPoolName() == null || reader.getPoolName().equals(writer.getPoolName())) {
			reader.setPoolName(READER_POOL_NAME);
		}
		try {
			return new HikariDataSource(reader);
		} catch (HikariPool.PoolInitializationException e) {
			log.warn("Reader database unreachable at startup ({}); starting anyway, reads fail until it is reachable: {}",
					config.getUrl(), ExceptionUtils.getRootCauseMessage(e));
			reader.setInitializationFailTimeout(-1);
			return new HikariDataSource(reader);
		}
	}

	@Bean
	@Primary
	public DataSource dataSource(@Qualifier("writerDataSource") DataSource writer,
			@Qualifier("readerDataSource") DataSource reader) {
		return new LazyConnectionDataSourceProxy(new ReadWriteRoutingDataSource(writer, reader));
	}

	/**
	 * Replaces Spring Boot's {@code db} health contributor, which would probe both pools twice (once
	 * each by bean, once more through the routing proxy) and turn the whole application DOWN when only
	 * the reader is. Each pool is probed once; the reader through {@link ReaderHealthIndicator}.
	 */
	@Bean
	@ConditionalOnEnabledHealthIndicator("db")
	public HealthContributor dbHealthContributor(@Qualifier("writerDataSource") DataSource writer,
			@Qualifier("readerDataSource") DataSource reader) {
		return CompositeHealthContributor.fromMap(Map.of(
				"writer", new DataSourceHealthIndicator(writer),
				READER_POOL_NAME, new ReaderHealthIndicator(new DataSourceHealthIndicator(reader))));
	}

	/**
	 * Spring Boot binds {@code jdbc.connections.*} gauges for every {@code DataSource} bean. The routing
	 * proxy unwraps to the writer, so its series would repeat the writer's under {@code name=dataSource}.
	 */
	@Bean
	public MeterFilter routingDataSourcePoolMetricsFilter() {
		return MeterFilter.deny(id -> id.getName().startsWith("jdbc.connections")
				&& ROUTING_POOL_METRICS_NAME.equals(id.getTag("name")));
	}
}
