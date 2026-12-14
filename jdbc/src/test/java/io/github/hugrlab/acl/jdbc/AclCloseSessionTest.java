package io.github.hugrlab.acl.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver;
import org.apache.arrow.driver.jdbc.shaded.com.google.protobuf.Any;
import org.apache.arrow.driver.jdbc.shaded.com.google.protobuf.ByteString;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallHeaders;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallStatus;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CloseSessionRequest;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CloseSessionResult;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightDescriptor;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightInfo;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServer;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServerMiddleware;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Location;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Result;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.NoOpFlightSqlProducer;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.impl.FlightSql;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Spec 017: a connection's close ends its session on the node - CloseSession sent with the connection's bearer and the
 * session's cookie, whether or not a catalog was named (Arrow 19 sends it only for a catalog property); a node that does
 * not answer it never fails the close.
 */
class AclCloseSessionTest {
	/** The headers a call came with - read by the producer through its call context. */
	static final class Headers implements FlightServerMiddleware {
		static final FlightServerMiddleware.Key<Headers> KEY = FlightServerMiddleware.Key.of("headers");
		final CallHeaders incoming;

		Headers(CallHeaders incoming) {
			this.incoming = incoming;
		}

		@Override
		public void onBeforeSendingHeaders(CallHeaders outgoing) {
			outgoing.insert("set-cookie", "acl_session=s1"); // as the door hands out its session
		}

		@Override
		public void onCallCompleted(CallStatus status) {
		}

		@Override
		public void onCallErrored(Throwable err) {
		}
	}

	/** What the server was asked to close (each call's bearer and cookie), and how it answers: closed, or a failure. */
	static final class Door extends NoOpFlightSqlProducer {
		final List<String> closes = new CopyOnWriteArrayList<>();
		volatile CallStatus refuse;

		@Override
		public FlightInfo getFlightInfoCatalogs(FlightSql.CommandGetCatalogs request, CallContext context,
		                                        FlightDescriptor descriptor) {
			throw CallStatus.UNIMPLEMENTED.withDescription("a call that earns the cookie").toRuntimeException();
		}

		/** The calls that end something, in order: a prepared statement's close, the session's. */
		final List<String> ends = new CopyOnWriteArrayList<>();

		@Override
		public void createPreparedStatement(FlightSql.ActionCreatePreparedStatementRequest request, CallContext context,
		                                    StreamListener<Result> listener) {
			FlightSql.ActionCreatePreparedStatementResult result = FlightSql.ActionCreatePreparedStatementResult
			    .newBuilder().setPreparedStatementHandle(ByteString.copyFromUtf8("h1")).build();
			listener.onNext(new Result(Any.pack(result).toByteArray()));
			listener.onCompleted();
		}

		@Override
		public void closePreparedStatement(FlightSql.ActionClosePreparedStatementRequest request, CallContext context,
		                                   StreamListener<Result> listener) {
			ends.add("prepared " + context.getMiddleware(Headers.KEY).incoming.get("cookie"));
			listener.onCompleted();
		}

		@Override
		public void closeSession(CloseSessionRequest request, CallContext context,
		                         StreamListener<CloseSessionResult> listener) {
			ends.add("session");
			CallHeaders headers = context.getMiddleware(Headers.KEY).incoming;
			closes.add(headers.get("authorization") + " | " + headers.get("cookie"));
			if (refuse != null) {
				listener.onError(refuse.toRuntimeException());
				return;
			}
			listener.onNext(new CloseSessionResult(CloseSessionResult.Status.CLOSED));
			listener.onCompleted();
		}
	}

	private RootAllocator allocator;
	private Door door;
	private FlightServer server;

	@BeforeEach
	void serve() throws Exception {
		allocator = new RootAllocator();
		door = new Door();
		server = FlightServer.builder(allocator, Location.forGrpcInsecure("localhost", 0), door)
		             .middleware(Headers.KEY, (info, incoming, context) -> new Headers(incoming))
		             .build()
		             .start();
	}

	@AfterEach
	void stop() throws Exception {
		server.close();
		allocator.close();
	}

	private Connection connect() throws SQLException {
		Properties p = new Properties();
		p.setProperty("useEncryption", "false");
		p.setProperty("token", "t1");
		Connection arrow = new ArrowFlightJdbcDriver().connect("jdbc:arrow-flight-sql://localhost:" + server.getPort(), p);
		return new AclConnection(arrow, AclConfig.Mode.DATA, false);
	}

	/** A call first: the door's cookie is what names the session to close. */
	private static void earnTheCookie(Connection conn) {
		try {
			conn.getMetaData().getCatalogs().close();
		} catch (SQLException expected) {
			// the stub answers UNIMPLEMENTED - with its cookie
		}
	}

	@Test
	void aCloseEndsTheSessionWithoutACatalog() throws Exception {
		Connection conn = connect();
		earnTheCookie(conn);
		conn.close();
		assertEquals(1, door.closes.size(), "one CloseSession: " + door.closes);
		assertTrue(door.closes.get(0).contains("Bearer t1"), "the connection's bearer: " + door.closes);
		assertTrue(door.closes.get(0).contains("acl_session=s1"), "the session's cookie: " + door.closes);
		assertTrue(conn.isClosed());
	}

	@Test
	void aNodeThatDoesNotAnswerNeverFailsTheClose() throws Exception {
		door.refuse = CallStatus.UNAVAILABLE.withDescription("draining");
		Connection conn = connect();
		earnTheCookie(conn);
		assertDoesNotThrow(conn::close);
		assertTrue(conn.isClosed());
		door.refuse = CallStatus.UNIMPLEMENTED; // an older node, or another server
		Connection other = connect();
		assertDoesNotThrow(other::close);
	}

	/** A statement left open is closed under the live session - before the session's close, as Arrow orders its own. */
	@Test
	void anOpenStatementIsClosedBeforeTheSession() throws Exception {
		Connection conn = connect();
		conn.prepareStatement("SELECT 1"); // never closed by the client
		conn.close();
		assertEquals(List.of("prepared acl_session=s1", "session"), door.ends);
	}

	@Test
	void aClosedConnectionSendsNothingMore() throws Exception {
		Connection conn = connect();
		earnTheCookie(conn);
		conn.close();
		conn.close();
		assertEquals(1, door.closes.size(), "a second close sends nothing: " + door.closes);
	}
}
