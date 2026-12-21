package io.github.hugrlab.acl.jdbc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.driver.jdbc.ArrowFlightConnection;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.CallCredentials;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.CallOptions;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.Channel;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.ClientCall;
import org.apache.arrow.driver.jdbc.shaded.io.grpc.ClientInterceptor;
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
	private volatile PoolTokens.Source user;
	private volatile boolean lost;
	private FlightSqlClient client;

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

	/** Whose calls these are from now on; null is the pool's own principal. */
	void actAs(PoolTokens.Source source) {
		user = source;
	}

	/** Whether the node said the session is gone. */
	boolean lost() {
		return lost;
	}

	/** Asks the node for the session's options: it runs nothing, and keeps the session from its idle end. */
	void touch(long timeoutMs) {
		client.getSessionOptions(new GetSessionOptionsRequest(), this,
		    org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOptions.timeout(timeoutMs, TimeUnit.MILLISECONDS));
	}

	@Override
	public <T extends AbstractStub<T>> T wrapStub(T stub) {
		return stub.withCallCredentials(this).withInterceptors(this);
	}

	@Override
	public void applyRequestMetadata(RequestInfo info, Executor executor, MetadataApplier applier) {
		executor.execute(() -> { // a renewal is a call to the identity provider
			Metadata headers = new Metadata();
			try {
				headers.put(AUTHORIZATION, "Bearer " + principal.get());
				PoolTokens.Source source = user;
				if (source != null) {
					headers.put(ACT_AS, source.get());
				}
			} catch (SQLException e) {
				applier.fail(Status.UNAUTHENTICATED.withDescription(e.getMessage()).withCause(e));
				return;
			} catch (RuntimeException e) { // the caller's own source of the user's token
				applier.fail(Status.UNAUTHENTICATED.withDescription("the token could not be had: " + e.getClass().getName())
				                 .withCause(e));
				return;
			}
			applier.apply(headers);
		});
	}

	@Override
	public <Q, A> ClientCall<Q, A> interceptCall(MethodDescriptor<Q, A> method, CallOptions options, Channel next) {
		return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, options)) {
			@Override
			public void start(Listener<A> listener, Metadata headers) {
				super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
					@Override
					public void onClose(Status status, Metadata trailers) {
						if (status.getCode() == Status.Code.UNAVAILABLE
						    || String.valueOf(status.getDescription()).contains("no longer usable - reconnect")) {
							lost = true;
						}
						super.onClose(status, trailers);
					}
				}, headers);
			}
		};
	}

	@Override
	public String toString() {
		return "PoolBinding"; // never a token
	}
}
