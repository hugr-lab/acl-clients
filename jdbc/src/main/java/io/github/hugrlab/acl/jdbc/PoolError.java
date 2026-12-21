package io.github.hugrlab.acl.jdbc;

import java.util.IdentityHashMap;
import java.util.Map;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightStatusCode;

/**
 * What an error on a lease of an {@link AclPool} means. {@link #of} reads it from the exception a call threw, or one that
 * wraps it - a framework's included.
 */
public enum PoolError {
	/** The user's token is refused: expired, or of an issuer or client the node does not trust. The user signs in again. */
	USER_TOKEN("28000"),
	/** The pool may not act for this user: none of the user's roles, or an administering one. */
	ACT_AS("28000"),
	/** The identity provider refused to exchange the user's token. */
	EXCHANGE("28000"),
	/** The node offers several identity providers, or none, and the pool names none. */
	IDP_NOT_CHOSEN("28000"),
	/** A lease acting for a user runs no transaction and changes no session state: the session is the pool's. */
	SESSION_STATE("25000"),
	/** The session is gone and was discarded; whether the statement ran is not known. */
	SESSION_LOST("08006"),
	/** The node is draining: a session lost, and the next lease opens one elsewhere. */
	DRAINING("08006"),
	/** Every session is leased. */
	TIMEOUT("08001"),
	/** The pool is closed. */
	CLOSED("08003");

	static final String LEASE_CLOSED = "the lease was closed";

	final String sqlState;

	PoolError(String sqlState) {
		this.sqlState = sqlState;
	}

	/** Whether the session was lost. */
	public boolean isSessionLost() {
		return this == SESSION_LOST || this == DRAINING;
	}

	/** What the error means, or null when it is an ordinary one - the statement's, a refusal of the user's rights. */
	public static PoolError of(Throwable error) {
		Map<Throwable, Boolean> seen = new IdentityHashMap<>();
		for (Throwable t = error; t != null && seen.put(t, true) == null; t = t.getCause()) {
			if (t instanceof PoolException own) {
				return own.error();
			}
			if (t instanceof FlightRuntimeException flight) {
				PoolError found = of(flight.status().code(), String.valueOf(flight.getMessage()));
				if (found != null) {
					return found;
				}
			}
		}
		return null;
	}

	static PoolError of(FlightStatusCode code, String message) {
		if (code == FlightStatusCode.UNAVAILABLE) {
			return message.contains("draining") ? DRAINING : SESSION_LOST;
		}
		if (message.contains("no longer usable - reconnect")) {
			return SESSION_LOST;
		}
		if (message.contains(LEASE_CLOSED)) {
			return CLOSED;
		}
		// the node's "acl: act_as - ..." of a statement that is a session's: a transaction, SET, USE
		if (message.contains("acl: act_as - ")
		    && (message.contains("statement run for a user") || message.contains("pool session"))) {
			return SESSION_STATE;
		}
		if (code == FlightStatusCode.UNAUTHORIZED) {
			if (message.contains("act_as: the user's token is refused")) {
				return USER_TOKEN;
			}
			return message.contains("acl: act_as") ? ACT_AS : null;
		}
		return null;
	}
}
