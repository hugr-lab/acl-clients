package io.github.hugrlab.acl.jdbc;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * The connection a client holds: Arrow's Flight SQL connection, with what the door needs said
 * differently (spec 006).
 *
 * <ul>
 * <li>{@code setCatalog} / {@code setSchema} are {@code USE <catalog>} / {@code USE SCHEMA <schema>}
 * (duckdb-acl spec 114) - Arrow sends Flight {@code SetSessionOptions}, which the door refuses;
 * {@code getCatalog} / {@code getSchema} read {@code current_database()} / {@code current_schema()},
 * kept until a {@code USE} through any statement of this connection.
 * <li>{@code acl.mode} sends every statement as data or management ({@code ACL }) SQL; {@code native} is a
 * native connection (duckdb-acl spec 201: {@code x-acl-statement-mode: native} on every call) - the node's
 * physical catalog as it is, statements and tree alike, the passthrough scope's alone (the node refuses the
 * connect to anyone else). Data and management connections' trees are the principal's virtual catalog.
 * <li>{@code acl.viewAs} declares the view-as mode on every call ({@code x-acl-view-as}, duckdb-acl spec 120.3), so a
 * session the door seats afresh is in it again; the connect makes one call, and a refusal fails it.
 * <li>results carry duckdb's types ({@link AclResultSet}).
 * <li>{@link AclIngest}: Flight SQL bulk ingest, a load by key included (spec 009).
 * </ul>
 */
final class AclConnection extends ForwardingConnection implements AclIngest {
	private final AclConfig.Mode mode;
	private final boolean nestedJson;
	private volatile boolean warmed;
	private volatile String[] current; // [catalog, schema], read once per USE
	private Connection handedOut = this; // what a statement calls its connection: a pool's lease (spec 018)

	AclConnection(Connection arrow, AclConfig config) throws SQLException {
		this(arrow, config.mode, config.nested == AclConfig.Nested.JSON);
		try {
			if (config.catalog != null) {
				setCatalog(config.catalog);
			}
			if (config.schema != null) {
				setSchema(config.schema);
			}
			// the mode rides every call (x-acl-view-as); one call now, so a refusal fails the connect - and a positive
			// check: a node that does not know the header ignores it, and the connection would be the viewer's own
			if (config.viewAs != null) {
				warm();
				proveViewAs();
			}
		} catch (SQLException e) {
			try {
				FlightSessionEnd.send(arrow); // a refused connect may have opened a session (a warm call ran)
				arrow.close();
			} catch (SQLException closing) {
				e.addSuppressed(closing);
			}
			throw e;
		}
	}

	AclConnection(Connection arrow, AclConfig.Mode mode, boolean nestedJson) {
		super(arrow);
		this.mode = mode;
		this.nestedJson = nestedJson;
	}

	boolean nestedJson() {
		return nestedJson;
	}

	AclConfig.Mode mode() {
		return mode;
	}

	Connection handedOut() {
		return handedOut;
	}

	/** This session for one lease of a pool, over Arrow's connection behind the lease's gate. */
	AclConnection leased(Connection gated) {
		AclConnection out = new AclConnection(gated, mode, nestedJson);
		out.warmed = true; // the pool's first call earned the cookie
		return out;
	}

	void handOut(Connection lease) {
		handedOut = lease;
	}

	String prefix(String sql) {
		return AclSql.prefix(mode, sql);
	}

	/** A call that may not go out yet: a statement, a prepare, a listing. */
	interface Call<T> {
		T run() throws SQLException;
	}

	/**
	 * Runs one call of a client's statement: a USE must land in the session the door identifies by its
	 * cookie, so if nothing has earned the cookie yet a cheap call goes first (see {@link #run(String)});
	 * a call that succeeded means the session exists; a text with a USE - whether it succeeded or not, a
	 * batch may have run part of it - makes {@code getCatalog} read again once it is done.
	 */
	<T> T call(boolean use, Call<T> call) throws SQLException {
		if (use && !warmed) {
			warm();
		}
		boolean ok = false;
		try {
			T result = call.run();
			ok = true;
			return result;
		} finally {
			if (ok) {
				warmed = true;
			}
			if (use) {
				current = null;
			}
		}
	}

	/** Ends the node's session first (spec 017: Arrow's close sends no CloseSession without a catalog property). */
	@Override
	public void close() throws SQLException {
		FlightSessionEnd.send(delegate);
		delegate.close();
	}

	/** Whether the node still serves the session: what a connection pool asks before it hands the connection out. */
	@Override
	public boolean isValid(int seconds) throws SQLException {
		if (seconds < 0) {
			throw new SQLException("isValid: a negative timeout");
		}
		return !isClosed() && ArrowSession.answers(delegate, seconds == 0 ? 30_000L : seconds * 1000L);
	}

	/** Arrow's connection: what the metadata listings run on, never prefixed. */
	Connection arrow() {
		return delegate;
	}

	/**
	 * Runs one of the driver's own statements on Arrow's connection, unprefixed. The door identifies a
	 * client's session by a cookie it hands out on the first call; a USE sent as the first call of a
	 * connection would go to a per-call session and be lost (duckdb-acl spec 050), so a cheap call
	 * earns the cookie first.
	 */
	private void run(String sql) throws SQLException {
		call(true, () -> {
			try (Statement s = delegate.createStatement()) {
				return s.execute(sql);
			}
		});
	}

	/**
	 * Proves the node took the view-as mode: in it a table function's rows are refused (duckdb-acl spec 120.3,
	 * "metadata only"); answered, the node ignored the header (older than the driver) - the connect fails, never handing
	 * out the viewer's own session under the role's name.
	 */
	private void proveViewAs() throws SQLException {
		try (Statement s = delegate.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM range(0)")) {
			while (rs.next()) {
				// drained
			}
		} catch (SQLException e) {
			if (String.valueOf(e.getMessage()).contains("metadata only") || causes(e).contains("metadata only")) {
				return;
			}
			throw new SQLException("acl.viewAs: the node did not confirm the view-as mode: " + e.getMessage(), e);
		}
		throw new SQLException("acl.viewAs: the node did not take the view-as mode - it may be older than the driver");
	}

	private static String causes(Throwable e) {
		StringBuilder out = new StringBuilder();
		for (Throwable t = e; t != null; t = t.getCause()) {
			out.append(t.getMessage()).append(" / ");
		}
		return out.toString();
	}

	/** The cookie's first call: only once one has succeeded is the session there for a USE. */
	private void warm() throws SQLException {
		try (Statement s = delegate.createStatement(); ResultSet rs = s.executeQuery("SELECT 1")) {
			while (rs.next()) {
				// drained
			}
		}
		warmed = true;
	}

	@Override
	public void setCatalog(String catalog) throws SQLException {
		if (catalog == null || catalog.isEmpty()) {
			return; // JDBC: a driver that does not support the name ignores it
		}
		run("USE " + AclSql.quoteIdentifier(catalog));
	}

	@Override
	public void setSchema(String schema) throws SQLException {
		if (schema == null || schema.isEmpty()) {
			return;
		}
		// a nested schema by its parts (duckdb-acl spec 116 / 114's addendum): USE SCHEMA "raw"."eu" - the dotted path
		// quoted whole is a one-part schema whose name holds a dot
		run("USE SCHEMA " + AclSql.quotePath(schema));
	}

	private String[] current() throws SQLException {
		String[] now = current;
		if (now == null) {
			try (Statement s = delegate.createStatement();
			     ResultSet rs = s.executeQuery("SELECT current_database(), current_schema()")) {
				now = rs.next() ? new String[] {rs.getString(1), rs.getString(2)} : new String[2];
			}
			warmed = true;
			current = now;
		}
		return now;
	}

	@Override
	public String getCatalog() throws SQLException {
		return current()[0];
	}

	@Override
	public String getSchema() throws SQLException {
		return current()[1];
	}

	@Override
	public DatabaseMetaData getMetaData() throws SQLException {
		return new AclDatabaseMetaData(this, delegate.getMetaData());
	}

	@Override
	public String nativeSQL(String sql) throws SQLException {
		return delegate.nativeSQL(prefix(sql));
	}

	@Override
	public Statement createStatement() throws SQLException {
		return new AclStatement(delegate.createStatement(), this);
	}

	@Override
	public Statement createStatement(int type, int concurrency) throws SQLException {
		return new AclStatement(delegate.createStatement(type, concurrency), this);
	}

	@Override
	public Statement createStatement(int type, int concurrency, int holdability) throws SQLException {
		return new AclStatement(delegate.createStatement(type, concurrency, holdability), this);
	}

	/** A prepare is a call too: one of a USE waits for the cookie (it is not the USE itself). */
	private <T> T prepare(String sql, Call<T> prepare) throws SQLException {
		if (!warmed && AclSql.containsUse(sql)) {
			warm();
		}
		return call(false, prepare);
	}

	@Override
	public PreparedStatement prepareStatement(String sql) throws SQLException {
		return new AclPreparedStatement(prepare(sql, () -> delegate.prepareStatement(prefix(sql))), this, sql);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
		return new AclPreparedStatement(
		    prepare(sql, () -> delegate.prepareStatement(prefix(sql), autoGeneratedKeys)), this, sql);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
		return new AclPreparedStatement(
		    prepare(sql, () -> delegate.prepareStatement(prefix(sql), columnIndexes)), this, sql);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
		return new AclPreparedStatement(
		    prepare(sql, () -> delegate.prepareStatement(prefix(sql), columnNames)), this, sql);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int type, int concurrency) throws SQLException {
		return new AclPreparedStatement(
		    prepare(sql, () -> delegate.prepareStatement(prefix(sql), type, concurrency)), this, sql);
	}

	@Override
	public PreparedStatement prepareStatement(String sql, int type, int concurrency, int holdability)
	    throws SQLException {
		return new AclPreparedStatement(
		    prepare(sql, () -> delegate.prepareStatement(prefix(sql), type, concurrency, holdability)), this, sql);
	}

	@Override
	public CallableStatement prepareCall(String sql) throws SQLException {
		return new AclCallableStatement(prepare(sql, () -> delegate.prepareCall(prefix(sql))), this, sql);
	}

	@Override
	public CallableStatement prepareCall(String sql, int type, int concurrency) throws SQLException {
		return new AclCallableStatement(
		    prepare(sql, () -> delegate.prepareCall(prefix(sql), type, concurrency)), this, sql);
	}

	@Override
	public CallableStatement prepareCall(String sql, int type, int concurrency, int holdability)
	    throws SQLException {
		return new AclCallableStatement(
		    prepare(sql, () -> delegate.prepareCall(prefix(sql), type, concurrency, holdability)), this, sql);
	}

	@Override
	public long ingest(String catalog, String schema, String table, java.io.InputStream arrowStream, Mode mode)
	    throws SQLException {
		return call(false, () -> FlightIngest.ingest(delegate, catalog, schema, table, arrowStream, mode));
	}

	@Override
	public <T> T unwrap(Class<T> iface) throws SQLException {
		return iface.isInstance(this) ? iface.cast(this) : delegate.unwrap(iface);
	}

	@Override
	public boolean isWrapperFor(Class<?> iface) throws SQLException {
		return iface.isInstance(this) || delegate.isWrapperFor(iface);
	}
}
