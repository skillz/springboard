package com.springboard.jpa.flyway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import javax.sql.DataSource;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class SpringboardFlywayAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(SpringboardFlywayAutoConfiguration.class));

	@Test
	void flywayMigrates_throughAMigrationDataSource_overTheOneSpringBootChose() {
		DataSource migrationDataSource = mock(DataSource.class);

		runner.run(context -> {
			FluentConfiguration configuration = new FluentConfiguration().dataSource(migrationDataSource);
			context.getBean(FlywayConfigurationCustomizer.class).customize(configuration);

			assertThat(configuration.getDataSource()).isInstanceOf(MigrationDataSource.class);
			assertThat(((MigrationDataSource) configuration.getDataSource()).getTargetDataSource())
					.isSameAs(migrationDataSource);
		});
	}
}
