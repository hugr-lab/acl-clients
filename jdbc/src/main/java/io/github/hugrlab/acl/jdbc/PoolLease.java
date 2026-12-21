package io.github.hugrlab.acl.jdbc;

import java.io.InputStream;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A lease of an {@link AclPool}: one session, exclusively, until its close gives it back. The session is the pool's, so
 * a lease that acts for a user changes nothing of it; the pool's own lease may, and such a session ends with it.
 */
final class PoolLease extends ForwardingConnection implements AclIngest {
	private final AclPool pool;
	private final AclPool.Session session;
	private final boolean acting;
	private final AtomicBoolean released = new AtomicBoolean();
	private final PoolGate gate;
	private volatile boolean changed;

	private PoolLease(AclPool pool, AclPool.Session session, boolean acting, PoolGate gate, AclConnection connection) {
		super(connection);
		this.pool = pool;
		this.session = session;
		this.acting = acting;
		this.gate = gate;
		connection.handOut(this);
	}

	static PoolLease of(AclPool pool, AclPool.Session session, boolean acting) {
		PoolGate gate = new PoolGate(() -> pool.give(session, true));
		return new PoolLease(pool, session, acting, gate,
		    session.connection.leased(gate.guard(Connection.class, session.connection.arrow())));
	}

	private void open() throws SQLException {
		if (released.get()) {
			throw new PoolException(PoolError.CLOSED, PoolError.LEASE_CLOSED, null);
		}
	}

	private void changes(String what) throws SQLException {
		open();
		if (acting) {
			throw new PoolException(PoolError.SESSION_STATE,
			    "a connection acting for a user takes no " + what + ": the session is the pool's", null);
		}
		changed = true;
	}

	/** Gives the session back - one that still runs a call, or was changed, ends instead; the call is cancelled. */
	@Override
	public void close() {
		end(changed || !acting && gate.changed());
	}

	/** JDBC's way to break a call that does not end. */
	@Override
	public void abort(Executor executor) {
		end(true);
	}

	private void end(boolean changed) {
		if (!released.compareAndSet(false, true)) {
			return;
		}
		if (gate.end()) {
			pool.give(session, changed);
		} else {
			session.binding.end(); // the call's thread gives the session up on its way out
		}
	}

	@Override
	public boolean isClosed() {
		return released.get();
	}

	@Override
	public boolean isValid(int seconds) throws SQLException {
		if (seconds < 0) {
			throw new SQLException("isValid: a negative timeout");
		}
		return !released.get() && session.answers(seconds == 0 ? 30_000L : seconds * 1000L);
	}

	// --- the session's state

	@Override
	public void setAutoCommit(boolean autoCommit) throws SQLException {
		open();
		if (!autoCommit) {
			changes("transaction");
		}
		delegate.setAutoCommit(autoCommit);
	}

	@Override
	public void commit() throws SQLException {
		changes("transaction");
		delegate.commit();
	}

	@Override
	public void rollback() throws SQLException {
		changes("transaction");
		delegate.rollback();
	}

	@Override
	public void rollback(Savepoint savepoint) throws SQLException {
		changes("transaction");
		delegate.rollback(savepoint);
	}

	@Override
	public Savepoint setSavepoint() throws SQLException {
		changes("transaction");
		return delegate.setSavepoint();
	}

	@Override
	public Savepoint setSavepoint(String name) throws SQLException {
		changes("transaction");
		return delegate.setSavepoint(name);
	}

	@Override
	public void setTransactionIsolation(int level) throws SQLException {
		changes("transaction isolation");
		delegate.setTransactionIsolation(level);
	}

	@Override
	public void setCatalog(String catalog) throws SQLException {
		changes("current catalog");
		delegate.setCatalog(catalog);
	}

	@Override
	public void setSchema(String schema) throws SQLException {
		changes("current schema");
		delegate.setSchema(schema);
	}

	/** JDBC's hint; the principal's rights are the policy's. */
	@Override
	public void setReadOnly(boolean readOnly) throws SQLException {
		open();
	}

	@Override
	public void setHoldability(int holdability) throws SQLException {
		changes("holdability");
		delegate.setHoldability(holdability);
	}

	@Override
	public void setTypeMap(Map<String, Class<?>> map) throws SQLException {
		changes("type map");
		delegate.setTypeMap(map);
	}

	@Override
	public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {
		changes("network timeout");
		delegate.setNetworkTimeout(executor, milliseconds);
	}

	@Override
	public void setClientInfo(String name, String value) throws SQLClientInfoException {
		throw new SQLClientInfoException("duckdb-acl: a pooled connection takes no client info", Map.of());
	}

	@Override
	public void setClientInfo(Properties properties) throws SQLClientInfoException {
		setClientInfo(null, null);
	}

	// --- what a released lease no longer does

	@Override
	public Statement createStatement() throws SQLException {
		open();
		return delegate.createStatement();
	}

	@Override
	public Statement createStatement(int type, int concurrency) throws SQLException {
		open();
		return delegate.createStatement(type, concurrency);
	}

	@Override
	public Statement createStatement(int type, int concurrency, int holdability) throws SQLException {
		open();
		return delegate.createStatement(type, concurrency, holdability);
	}

	@Override
	public PreparedStatement prepareStatement(String sql) throws SQLException {
		open();
		return delegate.prepareStatement(sql);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
		open();
		return delegate.prepareStatement(sql, autoGeneratedKeys);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
		open();
		return delegate.prepareStatement(sql, columnIndexes);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
		open();
		return delegate.prepareStatement(sql, columnNames);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int type, int concurrency) throws SQLException {
		open();
		return delegate.prepareStatement(sql, type, concurrency);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int type, int concurrency, int holdability)
	    throws SQLException {
		open();
		return delegate.prepareStatement(sql, type, concurrency, holdability);
	}

	@Override
	public CallableStatement prepareCall(String sql) throws SQLException {
		open();
		return delegate.prepareCall(sql);
	}

	@Override
	public CallableStatement prepareCall(String sql, int type, int concurrency) throws SQLException {
		open();
		return delegate.prepareCall(sql, type, concurrency);
	}

	@Override
	public CallableStatement prepareCall(String sql, int type, int concurrency, int holdability) throws SQLException {
		open();
		return delegate.prepareCall(sql, type, concurrency, holdability);
	}

	@Override
	public DatabaseMetaData getMetaData() throws SQLException {
		open();
		return delegate.getMetaData();
	}

	@Override
	public String getCatalog() throws SQLException {
		open();
		return delegate.getCatalog();
	}

	@Override
	public String getSchema() throws SQLException {
		open();
		return delegate.getSchema();
	}

	@Override
	public long ingest(String catalog, String schema, String table, InputStream arrowStream, Mode mode)
	    throws SQLException {
		open();
		return gate.run(() -> session.connection.ingest(catalog, schema, table, arrowStream, mode));
	}

	/** The lease itself: what is under it is the pool's session. */
	@Override
	public <T> T unwrap(Class<T> iface) throws SQLException {
		if (iface.isInstance(this)) {
			return iface.cast(this);
		}
		throw new SQLException("duckdb-acl: a pooled connection is no " + iface.getName());
	}

	@Override
	public boolean isWrapperFor(Class<?> iface) {
		return iface.isInstance(this);
	}

	@Override
	public String toString() {
		return "PoolLease[" + (acting ? "acting for a user" : "the pool's own") + (isClosed() ? ", closed]" : "]");
	}
}
