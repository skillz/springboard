package com.springboard.jpa.flyway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executor;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

class MigrationDataSourceTest {

	private final DataSource pool = mock(DataSource.class);
	private final Connection connection = mock(Connection.class);

	@Test
	void connections_haveNoNetworkTimeout() throws SQLException {
		when(pool.getConnection()).thenReturn(connection);

		assertThat(new MigrationDataSource(pool).getConnection()).isSameAs(connection);
		verify(connection).setNetworkTimeout(any(Executor.class), eq(0));
	}

	@Test
	void connectionsWithCredentials_haveNoNetworkTimeoutEither() throws SQLException {
		when(pool.getConnection("flyway", "secret")).thenReturn(connection);

		assertThat(new MigrationDataSource(pool).getConnection("flyway", "secret")).isSameAs(connection);
		verify(connection).setNetworkTimeout(any(Executor.class), eq(0));
	}
}
