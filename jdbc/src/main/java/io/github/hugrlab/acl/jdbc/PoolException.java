package io.github.hugrlab.acl.jdbc;

import java.sql.SQLException;

/** An error an {@link AclPool} raises itself; {@link PoolError#of} reads its meaning, as a node's. */
final class PoolException extends SQLException {
	private static final long serialVersionUID = 1L;

	private final PoolError error;

	PoolException(PoolError error, String message, Throwable cause) {
		super("duckdb-acl: " + message, error.sqlState, cause);
		this.error = error;
	}

	PoolError error() {
		return error;
	}
}
