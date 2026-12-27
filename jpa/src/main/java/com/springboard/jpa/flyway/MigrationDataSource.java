package com.springboard.jpa.flyway;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Hands Flyway connections with no network timeout, so a migration that runs longer than the pool's
 * {@code socketTimeout} (a {@code CREATE INDEX CONCURRENTLY} on a big table) isn't cut off. Hikari
 * restores the pool's timeout when the connection is returned.
 */
class MigrationDataSource extends DelegatingDataSource {

	MigrationDataSource(DataSource target) {
		super(target);
	}

	@Override
	public Connection getConnection() throws SQLException {
		return withoutNetworkTimeout(super.getConnection());
	}

	@Override
	public Connection getConnection(String username, String password) throws SQLException {
		return withoutNetworkTimeout(super.getConnection(username, password));
	}

	private Connection withoutNetworkTimeout(Connection connection) throws SQLException {
		connection.setNetworkTimeout(Runnable::run, 0);
		return connection;
	}
}
