package com.springboard.jpa.datasource;

import java.util.Map;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sends connections for {@code @Transactional(readOnly = true)} work to the reader and everything
 * else to the writer. Keyed on the transaction's read-only flag rather than
 * {@code Connection.setReadOnly}, which {@code JpaTransactionManager} only calls under some
 * Hibernate connection-handling modes.
 *
 * <p>Only correct behind a {@code LazyConnectionDataSourceProxy}: the flag is set after the
 * transaction begins, so the physical connection must not be fetched until the first statement.
 */
public class ReadWriteRoutingDataSource extends AbstractRoutingDataSource {

	enum Route {
		WRITER, READER
	}

	public ReadWriteRoutingDataSource(DataSource writer, DataSource reader) {
		setTargetDataSources(Map.of(Route.WRITER, writer, Route.READER, reader));
		setDefaultTargetDataSource(writer);
		afterPropertiesSet();
	}

	@Override
	protected Object determineCurrentLookupKey() {
		return TransactionSynchronizationManager.isCurrentTransactionReadOnly() ? Route.READER : Route.WRITER;
	}
}
