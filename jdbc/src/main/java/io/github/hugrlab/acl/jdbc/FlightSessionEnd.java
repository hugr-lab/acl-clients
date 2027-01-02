package io.github.hugrlab.acl.jdbc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.driver.jdbc.ArrowFlightConnection;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOption;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOptions;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CloseSessionRequest;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.FlightSqlClient;

/**
 * Spec 017: a connection's close ends its session on the node. Arrow's Flight SQL JDBC (19) sends {@code CloseSession}
 * from its close only when the connection named a {@code catalog} property - which the driver never passes (a catalog
 * is a USE, spec 006) - so the door's session outlived every close until its idle timeout (duckdb-acl spec 044: 900 s),
 * counted against the node's and the group's session caps and holding a drained node. Here it is sent on Arrow's own
 * client - its bearer in the call options, the session's cookie in its cookie middleware (a front routes the call by
 * it) - after the connection's open statements are closed (Arrow closes them before its client too), before Arrow's
 * close. Best effort: a node that does not answer, a session already gone or an Arrow whose
 * internals moved changes nothing of the close (the session then ends at its idle timeout, as before).
 */
final class FlightSessionEnd {
	/** How long a close waits for the node's answer: a node gone must not hold the client's close. */
	static final long TIMEOUT_MS = 5_000;

	private FlightSessionEnd() {
	}

	/** Sends {@code CloseSession} for the connection's session, unless Arrow's own close will; never throws. */
	static void send(Connection arrow) {
		try {
			if (arrow == null || arrow.isClosed()) {
				return;
			}
			ArrowFlightConnection connection = arrow.unwrap(ArrowFlightConnection.class);
			Object handler = call(connection, "getClientHandler");
			if (read(handler, "catalog") instanceof Optional<?> catalog && catalog.isPresent()) {
				return; // Arrow's close sends it
			}
			closeStatements(connection);
			FlightSqlClient client = (FlightSqlClient) read(handler, "sqlClient");
			CallOption[] options = (CallOption[]) call(handler, "getOptions");
			CallOption[] bounded = Arrays.copyOf(options, options.length + 1);
			bounded[options.length] = CallOptions.timeout(TIMEOUT_MS, TimeUnit.MILLISECONDS);
			client.closeSession(new CloseSessionRequest(), bounded);
		} catch (Throwable ignored) {
			// benign, as Arrow treats it: the node's idle timeout ends what this did not
		}
	}

	/**
	 * The connection's open statements closed first, as Arrow's own close does before its client: a prepared
	 * statement's close is a call under the session's cookie - after the CloseSession it would name a session gone (and
	 * a node may seat a new one for it).
	 */
	static void closeStatements(ArrowFlightConnection connection) {
		for (Statement statement : statements(connection)) {
			try {
				statement.close();
			} catch (SQLException | RuntimeException e) {
				// its own failure: the session's close goes on
			}
		}
	}

	/** The connection's open statements; none when Arrow keeps them elsewhere (its close still closes them). */
	static List<Statement> statements(ArrowFlightConnection connection) {
		List<Statement> out = new ArrayList<>();
		try {
			if (readInHierarchy(connection, "statementMap") instanceof Map<?, ?> map) { // Avatica's
				for (Object each : map.values()) {
					if (each instanceof Statement statement) {
						out.add(statement);
					}
				}
			}
		} catch (ReflectiveOperationException | RuntimeException e) {
			// none that is known
		}
		return out;
	}

	private static Object readInHierarchy(Object target, String name) throws ReflectiveOperationException {
		for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
			try {
				Field field = type.getDeclaredField(name);
				field.setAccessible(true);
				return field.get(target);
			} catch (NoSuchFieldException next) {
				// up
			}
		}
		throw new NoSuchFieldException(name);
	}

	static Object read(Object target, String name) throws ReflectiveOperationException {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}

	static Object call(Object target, String name) throws ReflectiveOperationException {
		Method method = target.getClass().getDeclaredMethod(name);
		method.setAccessible(true);
		return method.invoke(target);
	}
}
