package io.github.hugrlab.acl.jdbc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.driver.jdbc.ArrowFlightConnection;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.CallCredentials;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.CallOptions;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.Channel;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.ClientCall;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.ClientInterceptor;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.Deadline;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.ForwardingClientCall;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.ForwardingClientCallListener;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.Metadata;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.MethodDescriptor;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.Status;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.stub.AbstractStub;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOption;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.GetSessionOptionsRequest;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.grpc.CredentialCallOption;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.FlightSqlClient;

/**
 * Puts the pool's current bearer, and the user's token while a lease acts for one, on every call a pooled connection
 * makes (spec 018) - a prepared statement's close included. Arrow fixes a connection's credentials at its connect, as one
 * of the call options its handler sends: that one is replaced by this. Reached by reflection, as {@link FlightIngest}
 * reaches the client; when Arrow moves it, a pool does not open.
 */
final class PoolBinding extends CallCredentials
    implements org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOptions.GrpcCallOption, ClientInterceptor {
	private static final Metadata.Key<String> AUTHORIZATION =
	    Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
	private static final Metadata.Key<String> ACT_AS = Metadata.Key.of("x-acl-act-as", Metadata.ASCII_STRING_MARSHALLER);

	private final PoolTokens.Source principal;
	private volatile Lease lease; // whose calls these are; null between leases: then only the pool's own go out
	private volatile boolean lost;
	private volatile boolean uncertain;
	private final Set<ClientCall<?, ?>> running = ConcurrentHashMap.newKeySet();
	private FlightSqlClient client;

	/** One lease: the user it acts for, or the pool's own principal. A call keeps the one it started under. */
	private record Lease(PoolTokens.Source user) {
	}

	private static final Lease POOL = new Lease(null);

	/** What the pool itself does on a session, on this thread: as its own principal or as the lease's, by a deadline. */
	private record Work(boolean own, Deadline until) {
	}

	private static final ThreadLocal<Work> WORK = new ThreadLocal<>();

	private PoolBinding(PoolTokens.Source principal) {
		this.principal = principal;
	}

	static PoolBinding install(Connection arrow, PoolTokens.Source principal) throws SQLException {
		PoolBinding binding = new PoolBinding(principal);
		try {
			ArrowFlightConnection connection = arrow.unwrap(ArrowFlightConnection.class);
			Method handlerOf = ArrowFlightConnection.class.getDeclaredMethod("getClientHandler");
			handlerOf.setAccessible(true);
			Object handler = handlerOf.invoke(connection);
			Field options = handler.getClass().getDeclaredField("options");
			options.setAccessible(true);
			Set<CallOption> now = new LinkedHashSet<>();
			boolean replaced = false;
			for (Object option : (Set<?>) options.get(handler)) {
				if (option instanceof CredentialCallOption) {
					replaced = true;
				} else {
					now.add((CallOption) option);
				}
			}
			if (!replaced) {
				throw new NoSuchFieldException("the connection's credentials");
			}
			now.add(binding);
			options.set(handler, now);
			Field client = handler.getClass().getDeclaredField("sqlClient");
			client.setAccessible(true);
			binding.client = (FlightSqlClient) client.get(handler);
			return binding;
		} catch (ReflectiveOperationException | RuntimeException e) {
			throw new SQLException("duckdb-acl: this Arrow Flight SQL JDBC driver has not what a pool is built on: " + e, e);
		}
	}

	/** A lease begins: for a user, or with null for the pool's own principal. */
	void begin(PoolTokens.Source user) {
		lease = new Lease(user);
	}

	/** The lease is over: nobody's call goes out any more, and one still running is cancelled. */
	void end() {
		lease = null;
		running.forEach(call -> call.cancel(PoolError.LEASE_CLOSED, null));
	}

	/** Runs what the pool does for the lease that ends, as its user; a call that fails leaves the session uncertain. */
	static void closing(long timeoutMs, Runnable work) {
		as(new Work(false, Deadline.after(timeoutMs, TimeUnit.MILLISECONDS)), work);
	}

	/** Runs what the pool does for itself, whoever holds the session. */
	static void own(long timeoutMs, Runnable work) {
		as(new Work(true, Deadline.after(timeoutMs, TimeUnit.MILLISECONDS)), work);
	}

	private static void as(Work work, Runnable what) {
		Work before = WORK.get();
		WORK.set(work);
		try {
			what.run();
		} finally {
			WORK.set(before);
		}
	}

	/** Whether what the last lease left open could not be closed. */
	boolean uncertain() {
		return uncertain;
	}

	/** Whether the node said the session is gone. */
	boolean lost() {
		return lost;
	}

	/** Asks the node for the session's options: it runs nothing, and keeps the session from its idle end. */
	void touch(long timeoutMs) {
		own(timeoutMs, () -> client.getSessionOptions(new GetSessionOptionsRequest(), this));
	}

	@Override
	public <T extends AbstractStub<T>> T wrapStub(T stub) {
		return stub.withCallCredentials(this).withInterceptors(this);
	}

	/** Never asked: each call has the credentials of its lease ({@link #interceptCall}). */
	@Override
	public void applyRequestMetadata(RequestInfo info, Executor executor, MetadataApplier applier) {
		applier.fail(Status.INTERNAL.withDescription("duckdb-acl: a pooled call without its lease"));
	}

	private CallCredentials credentials(Lease whose) {
		return new CallCredentials() {
			@Override
			public void applyRequestMetadata(RequestInfo info, Executor executor, MetadataApplier applier) {
				if (whose == null) {
					applier.fail(Status.UNAUTHENTICATED.withDescription(PoolError.LEASE_CLOSED));
					return;
				}
				executor.execute(() -> { // a renewal is a call to the identity provider
					Metadata headers = new Metadata();
					try {
						headers.put(AUTHORIZATION, "Bearer " + sendable(principal.get(), "the pool's token"));
						if (whose.user() != null) {
							headers.put(ACT_AS, sendable(whose.user().get(), "the user's token"));
						}
					} catch (SQLException e) {
						applier.fail(Status.UNAUTHENTICATED.withDescription(e.getMessage()).withCause(e));
						return;
					} catch (RuntimeException e) { // the caller's own source of the user's token
						applier.fail(Status.UNAUTHENTICATED
						                 .withDescription("the token could not be had: " + e.getClass().getName()).withCause(e));
						return;
					}
					applier.apply(headers);
				});
			}
		};
	}

	/** gRPC drops a header it cannot send, and logs it: without the user's the call would be the pool's own. */
	private static String sendable(String token, String whose) throws SQLException {
		if (!PoolTokens.isSendable(token)) {
			throw new PoolException(PoolError.USER_TOKEN, whose + " is empty or has a character no token has", null);
		}
		return token;
	}

	@Override
	public <Q, A> ClientCall<Q, A> interceptCall(MethodDescriptor<Q, A> method, CallOptions options, Channel next) {
		Work work = WORK.get(); // Arrow starts a call on the thread that asked for it
		Lease whose = work != null && work.own() ? POOL : lease;
		CallOptions ours = options.withCallCredentials(credentials(whose));
		if (work != null) {
			ours = ours.withDeadline(work.until());
		}
		return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, ours)) {
			@Override
			public void start(Listener<A> listener, Metadata headers) {
				ClientCall<Q, A> call = this;
				if (whose != POOL) {
					running.add(call);
				}
				super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
					@Override
					public void onClose(Status status, Metadata trailers) {
						running.remove(call);
						if (status.getCode() == Status.Code.UNAVAILABLE
						    || String.valueOf(status.getDescription()).contains("no longer usable - reconnect")) {
							lost = true;
						}
						if (work != null && !work.own() && !status.isOk()) {
							uncertain = true;
						}
						super.onClose(status, trailers);
					}
				}, headers);
				if (whose != POOL && lease != whose) { // it ended as the call began
					cancel(PoolError.LEASE_CLOSED, null);
				}
			}
		};
	}

	@Override
	public String toString() {
		return "PoolBinding"; // never a token
	}
}
