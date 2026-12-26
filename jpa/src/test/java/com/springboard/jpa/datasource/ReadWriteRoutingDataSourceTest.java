package com.springboard.jpa.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class ReadWriteRoutingDataSourceTest {

	private final DataSource writer = mock(DataSource.class);
	private final DataSource reader = mock(DataSource.class);
	private final ReadWriteRoutingDataSource routing = new ReadWriteRoutingDataSource(writer, reader);

	@BeforeEach
	void connections() throws SQLException {
		Connection writerConnection = connection();
		Connection readerConnection = connection();
		when(writer.getConnection()).thenReturn(writerConnection);
		when(reader.getConnection()).thenReturn(readerConnection);
	}

	@AfterEach
	void clearSynchronization() {
		TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
	}

	private Connection connection() throws SQLException {
		Connection connection = mock(Connection.class);
		when(connection.createStatement()).thenReturn(mock(Statement.class));
		when(connection.prepareStatement(anyString())).thenReturn(mock(java.sql.PreparedStatement.class));
		return connection;
	}

	@Test
	void readOnlyTransaction_routesToReader_otherwiseWriter() {
		assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteRoutingDataSource.Route.WRITER);

		TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);

		assertThat(routing.determineCurrentLookupKey()).isEqualTo(ReadWriteRoutingDataSource.Route.READER);
	}

	@Test
	void noTransaction_usesWriter() throws SQLException {
		routing.getConnection();

		verify(writer).getConnection();
		verify(reader, never()).getConnection();
	}

	/**
	 * On its first getConnection the proxy fetches one connection, outside any transaction, to
	 * learn the driver's auto-commit and isolation defaults. That happens once per application
	 * and is not routing, so it's done and forgotten before each test.
	 */
	private LazyConnectionDataSourceProxy lazyProxy() throws SQLException {
		LazyConnectionDataSourceProxy proxy = new LazyConnectionDataSourceProxy(routing);
		proxy.getConnection().close();
		clearInvocations(writer, reader);
		return proxy;
	}

	@Test
	void behindLazyProxy_readOnlyTransactionReadsFromReader() throws SQLException {
		LazyConnectionDataSourceProxy dataSource = lazyProxy();
		TransactionTemplate readOnly = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
		readOnly.setReadOnly(true);

		readOnly.executeWithoutResult(status -> new JdbcTemplate(dataSource).execute("select 1"));

		verify(reader).getConnection();
		verify(writer, never()).getConnection();
	}

	@Test
	void behindLazyProxy_readWriteTransactionUsesWriter() throws SQLException {
		LazyConnectionDataSourceProxy dataSource = lazyProxy();
		TransactionTemplate readWrite = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

		readWrite.executeWithoutResult(status -> new JdbcTemplate(dataSource).execute("select 1"));

		verify(writer).getConnection();
		verify(reader, never()).getConnection();
	}
}
