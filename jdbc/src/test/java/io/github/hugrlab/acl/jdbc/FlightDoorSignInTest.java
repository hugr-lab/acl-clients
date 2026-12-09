package io.github.hugrlab.acl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.sql.SQLException;
import java.util.Properties;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallStatus;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServer;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Location;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.NoOpFlightProducer;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.auth2.BasicCallHeaderAuthenticator;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.auth2.GeneratedBearerTokenAuthenticator;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Spec 014: the password sign-in as a Flight server with Basic credentials and a bearer answer sees it. */
class FlightDoorSignInTest {
	private RootAllocator allocator;
	private FlightServer door;
	/** The sign-in headers each handshake carried (spec 015), "-" for one it did not. */
	private final java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();

	@BeforeEach
	void serve() throws IOException {
		allocator = new RootAllocator();
		// the door's shape: Basic credentials in, a bearer out in the answer's authorization header
		door = FlightServer.builder(allocator, Location.forGrpcInsecure("localhost", 0), new NoOpFlightProducer())
		           .middleware(org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServerMiddleware.Key.of("seen"),
		               (info, incoming, context) -> {
			               seen.add(header(incoming, "x-acl-sign-in") + "|" + header(incoming, "x-acl-issuer") + "|"
			                        + header(incoming, "x-acl-client"));
			               return new org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServerMiddleware() {
				               @Override
				               public void onBeforeSendingHeaders(
				                   org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallHeaders outgoing) {
				               }

				               @Override
				               public void onCallCompleted(CallStatus status) {
				               }

				               @Override
				               public void onCallErrored(Throwable err) {
				               }
			               };
		               })
		           .headerAuthenticator(new GeneratedBearerTokenAuthenticator(new BasicCallHeaderAuthenticator((user, pass) -> {
			           if ("alice".equals(user) && "secret".equals(pass)) {
				           return () -> user;
			           }
			           throw CallStatus.UNAUTHENTICATED.withDescription("acl: invalid user or password").toRuntimeException();
		           })))
		           .build()
		           .start();
	}

	@AfterEach
	void stop() throws Exception {
		door.close();
		allocator.close();
	}

	private static String header(org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallHeaders headers,
	                             String key) {
		String value = headers.get(key);
		return value == null ? "-" : value;
	}

	private static AclConfig config(int port, String user, String password, String... more) throws SQLException {
		Properties p = new Properties();
		for (int i = 0; i + 1 < more.length; i += 2) {
			p.setProperty(more[i], more[i + 1]);
		}
		p.setProperty("user", user);
		p.setProperty("password", password);
		p.setProperty("useEncryption", "false");
		return AclConfig.parse("jdbc:acl://localhost:" + port, p);
	}

	@Test
	void theDoorsBearerIsTheSignIn() throws Exception {
		String bearer = new FlightDoorSignIn().signIn(config(door.getPort(), "alice", "secret"));
		assertTrue(bearer != null && !bearer.isEmpty() && !bearer.contains("secret"), "a bearer, not the password");
	}

	/** Spec 015: the account the sign-in names travels as duckdb-acl spec 206's headers; auto sends none. */
	@Test
	void theAccountIsNamedOnTheHandshake() throws Exception {
		new FlightDoorSignIn().signIn(config(door.getPort(), "alice", "secret"));
		new FlightDoorSignIn().signIn(config(door.getPort(), "alice", "secret", "account", "native", "issuer", "kc"));
		new FlightDoorSignIn().signIn(
		    config(door.getPort(), "alice", "secret", "account", "idp", "issuer", "kc", "client", "desktop"));
		assertEquals(java.util.List.of("-|-|-", "native|-|-", "idp|kc|desktop"), seen,
		    "auto names nothing; native never names an issuer; idp names the one the connection chose");
	}

	@Test
	void aRefusalIsTheNodesReasonWithoutThePassword() {
		AuthException e = assertThrows(AuthException.class,
		    () -> new FlightDoorSignIn().signIn(config(door.getPort(), "bob", "hunter2")));
		assertTrue(e.getMessage().contains("the node refused the sign-in of bob: acl: invalid user or password"),
		    e.getMessage());
		assertTrue(!e.getMessage().contains("hunter2"), "the password is never in a message");
		assertEquals("28000", e.getSQLState());
	}

	@Test
	void aDoorThatAnswersNoBearerIsNamed() throws Exception {
		try (FlightServer bare = FlightServer.builder(allocator, Location.forGrpcInsecure("localhost", 0),
		         new NoOpFlightProducer()).build().start()) {
			AuthException e = assertThrows(AuthException.class,
			    () -> new FlightDoorSignIn().signIn(config(bare.getPort(), "alice", "secret")));
			assertTrue(e.getMessage().contains("without a bearer"), e.getMessage());
		}
	}

	@Test
	void anUnreachableDoorIsNotARefusal() throws Exception {
		int closed;
		try (ServerSocket s = new ServerSocket(0)) {
			closed = s.getLocalPort();
		}
		int port = closed;
		IOException e = assertThrows(IOException.class,
		    () -> new FlightDoorSignIn().signIn(config(port, "alice", "secret")));
		assertTrue(e.getMessage().contains("did not answer the sign-in"), e.getMessage());
	}
}
