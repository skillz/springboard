package com.springboard.jpa.flyway;

import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;

/**
 * Migrations run without the writer's socket timeout: Spring Boot hands Flyway the migration
 * {@code DataSource} before it applies customizers, and this one wraps it in {@link MigrationDataSource}.
 */
@AutoConfiguration
@ConditionalOnClass(Flyway.class)
public class SpringboardFlywayAutoConfiguration {

	@Bean
	public FlywayConfigurationCustomizer migrationsWithoutSocketTimeout() {
		return configuration -> configuration.dataSource(new MigrationDataSource(configuration.getDataSource()));
	}
}
