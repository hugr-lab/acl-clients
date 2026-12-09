package io.github.hugrlab.acl.jdbc;

import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallHeaders;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallInfo;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallOptions;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallStatus;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightClient;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightClientMiddleware;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.auth2.BasicAuthCredentialWriter;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.grpc.CredentialCallOption;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.memory.RootAllocator;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The password sign-in over the door's Flight Handshake: the user and password as Basic credentials, the bearer from
 * the answer's {@code authorization} header - what Arrow's own {@code authenticateBasicToken} does, with the bearer
 * kept as text so the driver hands it to Arrow's JDBC connection like any other token.
 */
final class FlightDoorSignIn implements DoorSignIn {
	/** The door runs an IdP's password grant for a user it does not know: the IdP's time too. */
	static final long TIMEOUT_SECONDS = 60;

	@Override
	public String signIn(AclConfig config) throws AuthException, IOException {
		AtomicReference<String> bearer = new AtomicReference<>();
		FlightClientMiddleware.Factory capture = (CallInfo info) -> new FlightClientMiddleware() {
			@Override
			public void onBeforeSendingHeaders(CallHeaders outgoing) {
				// spec 015 (duckdb-acl spec 206): the account the sign-in names, and for an IdP's, which one
				if (config.account != AclConfig.Account.AUTO) {
					outgoing.insert("x-acl-sign-in", config.account == AclConfig.Account.NATIVE ? "native" : "idp");
				}
				if (config.account == AclConfig.Account.IDP) {
					if (config.issuer != null) {
						outgoing.insert("x-acl-issuer", config.issuer);
					}
					if (config.client != null) {
						outgoing.insert("x-acl-client", config.client);
					}
				}
			}

			@Override
			public void onHeadersReceived(CallHeaders incoming) {
				String value = incoming.get("authorization");
				if (value != null && value.regionMatches(true, 0, "Bearer ", 0, 7)) {
					bearer.set(value.substring(7).trim());
				}
			}

			@Override
			public void onCallCompleted(CallStatus status) {
			}
		};
		try (RootAllocator allocator = new RootAllocator()) {
			FlightClient client = FlightDoor.connect(config, allocator, capture);
			try {
				client.handshake(new CredentialCallOption(new BasicAuthCredentialWriter(config.user, config.password)),
				    CallOptions.timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS));
			} finally {
				FlightDoor.close(client);
			}
		} catch (FlightRuntimeException e) {
			if (UntrustedDoorException.isCertificateFailure(e)) {
				throw new UntrustedDoorException(config.host, config.port, e);
			}
			switch (e.status().code()) {
			case UNAUTHENTICATED:
			case UNAUTHORIZED:
			case INVALID_ARGUMENT:
				throw new AuthException("the node refused the sign-in of " + config.user + ": " + reason(e), e);
			default:
				throw new IOException("the door at " + config.host + ":" + config.port
				                          + " did not answer the sign-in: " + reason(e),
				    e);
			}
		} catch (RuntimeException e) {
			if (UntrustedDoorException.isCertificateFailure(e)) {
				throw new UntrustedDoorException(config.host, config.port, e);
			}
			throw new IOException("the door at " + config.host + ":" + config.port + " did not answer the sign-in: "
			                          + e.getMessage(),
			    e);
		}
		String answered = bearer.get();
		if (answered == null || answered.isEmpty()) {
			throw new AuthException("the door at " + config.host + ":" + config.port
			                        + " answered the sign-in without a bearer - it predates the password sign-in "
			                        + "(duckdb-acl spec 064)");
		}
		return answered;
	}

	/** The door's own words: gRPC's status description, never the credentials it was sent. */
	private static String reason(FlightRuntimeException e) {
		String description = e.status().description();
		return description == null || description.isEmpty() ? e.status().code().toString() : description;
	}
}
