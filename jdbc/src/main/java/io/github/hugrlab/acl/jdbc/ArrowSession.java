package io.github.hugrlab.acl.jdbc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.driver.jdbc.ArrowFlightConnection;
import org.apache.arrow.driver.jdbc.ArrowFlightStatement;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOption;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOptions;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightStatusCode;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.GetSessionOptionsRequest;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.FlightSqlClient;

/** Spec 022: what Arrow's driver leaves undone for a session on a node that may go: its statements, its health. */
final class ArrowSession {
	private ArrowSession() {
	}

	/**
	 * Closes what a Statement ran before, as it is about to run another text. Arrow prepares every text on the node and
	 * closes only the Statement's last one: an earlier one stayed open until the connection's end, and a session with an
	 * open prepared statement cannot leave a node that drains (hugr-platform spec 040). Its result goes first, which JDBC
	 * closes then anyway. Another driver's statement, or a pool's guarded one, is left alone: the guard does this itself.
	 */
	static void closeLast(Statement statement) {
		if (!(statement instanceof ArrowFlightStatement arrow)) {
			return;
		}
		try {
			if (arrow.isClosed() || arrow.isCloseOnCompletion()) {
				return; // closing its result would close the Statement itself
			}
			ResultSet open = arrow.getResultSet();
			if (open != null) {
				open.close();
			}
			arrow.getConnection().getMeta().closeStatement(arrow.handle);
		} catch (SQLException | RuntimeException e) {
			// the next text says what is wrong with the session
		}
	}

	/**
	 * Whether the node still serves the connection's session - it is asked for the session's options, which runs nothing.
	 * Arrow's own isValid asks nobody, so a connection pool would hand out a connection that is dead for good: one whose
	 * node is gone and whose token has expired since. No answer in time says so only of a connection with no statement
	 * open: while one runs or its result is read, the answer waits behind it.
	 */
	static boolean answers(Connection arrow, long timeoutMs) {
		ArrowFlightConnection connection;
		FlightSqlClient client;
		CallOption[] options;
		try {
			connection = arrow.unwrap(ArrowFlightConnection.class);
			Object handler = FlightSessionEnd.call(connection, "getClientHandler");
			client = (FlightSqlClient) FlightSessionEnd.read(handler, "sqlClient");
			options = (CallOption[]) FlightSessionEnd.call(handler, "getOptions");
		} catch (ReflectiveOperationException | SQLException | RuntimeException e) {
			return true; // an Arrow whose internals moved: open, which is all its own answer says
		}
		CallOption[] bounded = Arrays.copyOf(options, options.length + 1);
		bounded[options.length] = CallOptions.timeout(timeoutMs, TimeUnit.MILLISECONDS);
		try {
			client.getSessionOptions(new GetSessionOptionsRequest(), bounded);
			return true;
		} catch (FlightRuntimeException e) {
			FlightStatusCode code = e.status().code();
			return code == FlightStatusCode.UNIMPLEMENTED // another server: it did answer
			    || code == FlightStatusCode.TIMED_OUT && !FlightSessionEnd.statements(connection).isEmpty();
		} catch (RuntimeException e) {
			return false;
		}
	}
}
