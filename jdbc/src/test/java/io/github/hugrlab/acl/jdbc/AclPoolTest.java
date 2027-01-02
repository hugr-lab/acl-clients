package io.github.hugrlab.acl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.apache.arrow.driver.jdbc.shaded.com.google.protobuf.Any;
import org.apache.arrow.driver.jdbc.shaded.com.google.protobuf.ByteString;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallHeaders;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CallStatus;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CloseSessionRequest;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.CloseSessionResult;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightDescriptor;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightEndpoint;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightInfo;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServer;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightServerMiddleware;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.GetSessionOptionsRequest;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.GetSessionOptionsResult;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Location;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Result;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Ticket;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.NoOpFlightSqlProducer;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.sql.impl.FlightSql;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Spec 018: the pool over a door that records each call's bearer, user and session. */
@Timeout(60)
class AclPoolTest {
	record Call(String what, String bearer, String user, String session) {
	}

	private static final Schema WHO = new Schema(List.of(Field.nullable("who", ArrowType.Utf8.INSTANCE)));

	/** The headers of a call, and a session for a call that names none. */
	static final class Headers implements FlightServerMiddleware {
		static final FlightServerMiddleware.Key<Headers> KEY = FlightServerMiddleware.Key.of("headers");
		static final AtomicInteger SESSIONS = new AtomicInteger();
		final String bearer;
		final String user;
		final String session;
		private final boolean fresh;

		Headers(CallHeaders incoming) {
			bearer = incoming.get("authorization");
			user = incoming.get("x-acl-act-as");
			String cookie = incoming.get("cookie");
			fresh = cookie == null;
			session = fresh ? "s" + SESSIONS.incrementAndGet() : cookie.replace("acl_session=", "");
		}

		@Override
		public void onBeforeSendingHeaders(CallHeaders outgoing) {
			if (fresh) {
				outgoing.insert("set-cookie", "acl_session=" + session);
			}
		}

		@Override
		public void onCallCompleted(CallStatus status) {
		}

		@Override
		public void onCallErrored(Throwable err) {
		}
	}

	final class Door extends NoOpFlightSqlProducer {
		final List<Call> calls = new CopyOnWriteArrayList<>();
		volatile Function<Call, RuntimeException> refuses = call -> null;

		private Call note(String what, CallContext context) {
			Headers h = context.getMiddleware(Headers.KEY);
			Call call = new Call(what, h.bearer, h.user, h.session);
			calls.add(call);
			RuntimeException refused = refuses.apply(call);
			if (refused != null) {
				throw refused;
			}
			return call;
		}

		List<Call> of(String what) {
			return calls.stream().filter(c -> c.what.startsWith(what)).toList();
		}

		@Override
		public void createPreparedStatement(FlightSql.ActionCreatePreparedStatementRequest request, CallContext context,
		                                    StreamListener<Result> listener) {
			note("prepare " + request.getQuery(), context);
			listener.onNext(new Result(Any.pack(FlightSql.ActionCreatePreparedStatementResult.newBuilder()
			                                        .setPreparedStatementHandle(ByteString.copyFromUtf8(request.getQuery()))
			                                        .setDatasetSchema(ByteString.copyFrom(WHO.serializeAsMessage())).build())
			                               .toByteArray()));
			listener.onCompleted();
		}

		@Override
		public void closePreparedStatement(FlightSql.ActionClosePreparedStatementRequest request, CallContext context,
		                                   StreamListener<Result> listener) {
			note("close", context);
			listener.onCompleted();
		}

		@Override
		public FlightInfo getFlightInfoPreparedStatement(FlightSql.CommandPreparedStatementQuery command,
		                                                 CallContext context, FlightDescriptor descriptor) {
			note("info", context);
			return new FlightInfo(WHO, descriptor,
			    List.of(new FlightEndpoint(new Ticket(Any.pack(command).toByteArray()))), -1, -1);
		}

		@Override
		public void getStreamPreparedStatement(FlightSql.CommandPreparedStatementQuery command, CallContext context,
		                                       ServerStreamListener listener) {
			Call call = note("stream", context);
			try (VectorSchemaRoot root = VectorSchemaRoot.create(WHO, allocator)) {
				((VarCharVector) root.getVector(0)).setSafe(0, String.valueOf(call.user).getBytes(StandardCharsets.UTF_8));
				root.setRowCount(1);
				listener.start(root);
				listener.putNext();
				listener.completed();
			}
		}

		@Override
		public void getSessionOptions(GetSessionOptionsRequest request, CallContext context,
		                              StreamListener<GetSessionOptionsResult> listener) {
			note("touch", context);
			listener.onNext(new GetSessionOptionsResult(Map.of()));
			listener.onCompleted();
		}

		@Override
		public void closeSession(CloseSessionRequest request, CallContext context,
		                         StreamListener<CloseSessionResult> listener) {
			note("end", context);
			listener.onNext(new CloseSessionResult(CloseSessionResult.Status.CLOSED));
			listener.onCompleted();
		}
	}

	private RootAllocator allocator;
	private Door door;
	private FlightServer server;
	private HttpServer idp;
	private final List<Map<String, String>> grants = new CopyOnWriteArrayList<>();
	private volatile long life = 300;
	private volatile String refuseExchange;
	@TempDir
	Path files;

	@BeforeEach
	void serve() throws Exception {
		allocator = new RootAllocator();
		door = new Door();
		server = FlightServer.builder(allocator, Location.forGrpcInsecure("localhost", 0), door)
		             .middleware(Headers.KEY, (info, incoming, context) -> new Headers(incoming))
		             .build()
		             .start();
		idp = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		idp.createContext("/token", ex -> {
			Map<String, String> form =
			    Flows.query(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			grants.add(form);
			boolean exchange = form.get("grant_type").endsWith("token-exchange");
			boolean refused = exchange && refuseExchange != null;
			String subject = exchange ? PoolTokens.User.of(form.get("subject_token")).subject() : form.get("client_id");
			byte[] body = (refused ? "{\"error\":\"" + refuseExchange + "\"}"
			                       : "{\"access_token\":\"" + jwt("platform", subject, life) + "\",\"expires_in\":" + life + "}")
			                  .getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(refused ? 400 : 200, body.length);
			ex.getResponseBody().write(body);
			ex.close();
		});
		idp.start();
	}

	@AfterEach
	void stop() throws Exception {
		idp.stop(0);
		server.close();
		allocator.close();
	}

	private static final AtomicInteger TOKENS = new AtomicInteger();

	private static String jwt(String issuer, String subject, long life) {
		String claims = "{\"iss\":\"" + issuer + "\",\"sub\":\"" + subject + "\",\"exp\":" + (Flows.now() + life)
		    + ",\"jti\":\"" + TOKENS.incrementAndGet() + "\"}";
		return "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes(StandardCharsets.UTF_8))
		    + ".sig";
	}

	private Credential file(String name, String content) throws Exception {
		Path path = files.resolve(name);
		Files.writeString(path, content + "\n");
		return Credential.file(path);
	}

	private DoorIssuer issuer(String name, boolean signsIn) {
		String url = "http://127.0.0.1:" + idp.getAddress().getPort();
		return new DoorIssuer(name, url + "/" + name, signsIn ? url + "/token" : null, null, null, List.of());
	}

	private AclPool.Builder builder() {
		return AclPool.builder("jdbc:acl://localhost:" + server.getPort() + "?useEncryption=false")
		    .signIns(config -> List.of(issuer("platform", true), issuer("cluster", false)),
		        config -> jwt("local", config.user + "/" + config.password + "/" + config.account, 300));
	}

	private AclPool.Builder service() throws Exception {
		return builder().clientCredentials("svc", file("secret", "s3"));
	}

	private static String who(Connection c) throws SQLException {
		try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT who")) {
			assertTrue(rs.next());
			return rs.getString(1);
		}
	}

	private static PoolError meaning(org.junit.jupiter.api.function.Executable call) {
		return PoolError.of(assertThrows(SQLException.class, call));
	}

	@Test
	void everyCallOfALeaseIsItsUsers() throws Exception {
		String ann = jwt("platform", "ann", 300);
		String bob = jwt("platform", "bob", 300);
		try (AclPool pool = service().build()) {
			try (Connection c = pool.getConnection(ActAs.token(ann))) {
				assertEquals(ann, who(c));
				c.prepareStatement("SELECT open"); // left to the release
			}
			try (Connection c = pool.getConnection()) {
				assertEquals("null", who(c));
			}
			try (Connection c = pool.actingFor(ActAs.token(bob)).getConnection()) {
				assertEquals(bob, who(c));
			}
			assertEquals(1, pool.stats().opened());
			assertEquals(3, pool.stats().acquires());
			assertEquals(2, pool.stats().actingAcquires());
		}
		List<Call> calls = door.calls.stream().filter(c -> !c.what.equals("touch") && !c.what.equals("end")).toList();
		int own = 0;
		for (Call call : calls) {
			assertTrue(call.bearer.startsWith("Bearer e30."), call.toString());
			own += call.user == null ? 1 : 0;
		}
		assertEquals(4, own, "the pool's own lease: prepare, info, stream, close - " + calls);
		assertEquals(6, calls.stream().filter(c -> ann.equals(c.user)).count(), "ann's, the open statement's close too");
		assertEquals(1, calls.stream().map(Call::session).distinct().count(), "one session");
		assertNull(door.of("end").get(0).user, "the session's end is the pool's");
	}

	@Test
	void aPrincipalOfEachKind() throws Exception {
		Credential pod = file("pod", jwt("cluster", "pod", 300));
		try (AclPool pool = builder().workload(pod).build(); Connection c = pool.getConnection()) {
			who(c);
		}
		assertTrue(door.calls.stream().allMatch(c -> "pod".equals(PoolTokens.User.of(c.bearer.substring(7)).subject())));
		assertTrue(grants.isEmpty(), "a workload's own token asks no identity provider");
		try (AclPool pool = builder().clientAssertion("svc", pod).build()) {
			assertEquals(1, pool.stats().total());
		}
		assertEquals("urn:ietf:params:oauth:client-assertion-type:jwt-bearer", grants.get(0).get("client_assertion_type"));
		assertNull(grants.get(0).get("client_secret"));
		door.calls.clear();
		try (AclPool pool = builder().nativeUser("mcp", file("password", "pw")).build()) {
			assertEquals("mcp/pw/NATIVE",
			    PoolTokens.User.of(door.calls.get(0).bearer.substring(7)).subject());
		}
	}

	@Test
	void theBearerIsRenewedOnAnOpenSession() throws Exception {
		life = 2;
		try (AclPool pool = service().build()) {
			who1(pool);
			Thread.sleep(2200);
			who1(pool);
			assertEquals(1, pool.stats().opened());
		}
		List<String> bearers = door.of("stream").stream().map(Call::bearer).toList();
		assertNotEquals(bearers.get(0), bearers.get(1));
	}

	private static void who1(AclPool pool) throws SQLException {
		try (Connection c = pool.getConnection()) {
			who(c);
		}
	}

	@Test
	void aUsersTokenIsExchangedOnceAndNeverSentAsItIs() throws Exception {
		String ann = jwt("front", "ann", 300);
		try (AclPool pool = service().exchange("hugr").build()) {
			for (int i = 0; i < 3; i++) {
				try (Connection c = pool.getConnection(ActAs.token(ann))) {
					assertEquals("ann", PoolTokens.User.of(who(c)).subject());
				}
			}
			assertEquals(1, pool.stats().exchanges());
			assertEquals(2, pool.stats().affinityHits());
			assertEquals(PoolError.USER_TOKEN,
			    meaning(() -> pool.getConnection(ActAs.token(jwt("front", "ann", -5)))));
			refuseExchange = "access_denied";
			assertEquals(PoolError.EXCHANGE, meaning(() -> pool.getConnection(ActAs.token(jwt("front", "bob", 300)))));
			assertEquals(0, pool.stats().leased());
		}
		assertTrue(door.calls.stream().noneMatch(c -> ann.equals(c.user)));
		Map<String, String> form = grants.get(1);
		assertEquals("hugr", form.get("audience"));
		assertEquals(ann, form.get("subject_token"));
	}

	@Test
	void aTokenIsAskedForEachCall() throws Exception {
		AtomicInteger asked = new AtomicInteger();
		String first = jwt("platform", "ann", 300);
		String second = jwt("platform", "ann", 300);
		try (AclPool pool = service().build()) {
			try (Connection c = pool.getConnection(ActAs.token(() -> asked.get() == 0 ? first : asked.get() == 1 ? second : ""))) {
				assertEquals(first, who(c));
				asked.set(1);
				assertEquals(second, who(c));
				asked.set(2);
				assertEquals(PoolError.USER_TOKEN, meaning(() -> who(c)));
			}
			assertEquals(PoolError.USER_TOKEN, meaning(() -> pool.getConnection(ActAs.token(""))));
			assertTrue(door.of("stream").stream().allMatch(c -> c.user != null));
		}
	}

	@Test
	void theSessionIsThePools() throws Exception {
		try (AclPool pool = service().build()) {
			try (Connection c = pool.getConnection(ActAs.token(jwt("platform", "ann", 300)))) {
				assertEquals(PoolError.SESSION_STATE, meaning(() -> c.setAutoCommit(false)));
				assertEquals(PoolError.SESSION_STATE, meaning(() -> c.setSchema("s")));
				assertEquals(PoolError.SESSION_STATE, meaning(c::commit));
				c.setAutoCommit(true);
				c.setReadOnly(true);
				assertSame(c, c.createStatement().getConnection(), "a statement names the lease, not the session");
				assertThrows(SQLException.class, () -> c.unwrap(AclConnection.class));
			}
			assertEquals(1, pool.stats().opened());
			try (Connection own = pool.getConnection()) {
				own.setSchema("s");
			}
			who1(pool);
			assertEquals(2, pool.stats().opened(), "a session with a USE of its own is not handed on");
			try (Connection own = pool.getConnection(); Statement s = own.createStatement()) {
				s.execute("USE other");
			}
			who1(pool);
			assertEquals(3, pool.stats().opened());
			assertEquals(0, pool.stats().replaced());
		}
	}

	/** A connection of no pool of ours. */
	private Connection plain() throws SQLException {
		java.util.Properties p = new java.util.Properties();
		p.setProperty("useEncryption", "false");
		p.setProperty("token", "t1");
		return new AclConnection(new org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver().connect(
		    "jdbc:arrow-flight-sql://localhost:" + server.getPort(), p), AclConfig.Mode.DATA, false);
	}

	/** Spec 022: an open prepared statement holds the session on its node, so a Statement leaves none behind. */
	private void runsAgain(Connection c) throws SQLException {
		door.calls.clear();
		try (Statement s = c.createStatement()) {
			for (int i = 0; i < 3; i++) {
				assertTrue(s.executeQuery("SELECT " + i).next()); // the result before it is left open
			}
			assertEquals(List.of("prepare SELECT 0", "close", "prepare SELECT 1", "close", "prepare SELECT 2"),
			    door.calls.stream().map(Call::what).filter(w -> w.startsWith("prepare") || w.equals("close")).toList());
		}
		assertEquals(3, door.of("close").size(), "and the last one with the Statement");
		assertEquals(1, door.calls.stream().map(Call::user).distinct().count(), "all as the same user: " + door.calls);
	}

	@Test
	void aStatementRunAgainClosesWhatItRanBefore() throws Exception {
		try (Connection c = plain()) {
			runsAgain(c);
		}
		try (AclPool pool = service().build();
		     Connection c = pool.getConnection(ActAs.token(jwt("platform", "ann", 300)))) {
			runsAgain(c);
		}
	}

	/** Spec 022: what a general connection pool asks of a connection before it hands it out. */
	@Test
	void aConnectionIsValidWhileItsNodeSaysSo() throws Exception {
		try (Connection c = plain()) {
			assertTrue(c.isValid(5));
			assertEquals(1, door.of("touch").size(), "the node is asked");
			door.refuses = call -> CallStatus.UNAUTHENTICATED.withDescription("acl: authentication failed").toRuntimeException();
			assertFalse(c.isValid(5), "a session its token does not open any more");
			door.refuses = call -> CallStatus.UNIMPLEMENTED.toRuntimeException();
			assertTrue(c.isValid(5), "a server without session options is there");
			java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
			hold(call -> call.what.equals("touch"), never);
			assertFalse(c.isValid(1), "a node that does not answer in time");
			try (Statement s = c.createStatement()) {
				assertTrue(c.isValid(1), "the answer may wait behind a statement");
			}
			assertFalse(c.isValid(1), "which is closed by now");
			never.countDown();
			door.refuses = call -> null;
			assertThrows(SQLException.class, () -> c.isValid(-1));
			c.close();
			int asked = door.of("touch").size();
			assertFalse(c.isValid(5));
			assertEquals(asked, door.of("touch").size(), "a closed one asks nobody");
		}
	}

	@Test
	void aClosedLeaseDoesNothingMore() throws Exception {
		try (AclPool pool = service().build()) {
			Connection c = pool.getConnection();
			PreparedStatement s = c.prepareStatement("SELECT 1");
			assertTrue(c.isValid(5));
			c.close();
			c.close();
			assertTrue(c.isClosed());
			assertFalse(c.isValid(5));
			assertEquals(1, pool.stats().idle());
			assertEquals(PoolError.CLOSED, meaning(c::createStatement));
			assertThrows(SQLException.class, s::executeQuery, "a statement kept from a lease ends with it");
		}
	}

	/** Holds the calls {@code which} names until the latch opens; what it answers has been reached once. */
	private java.util.concurrent.CountDownLatch hold(Function<Call, Boolean> which,
	                                                 java.util.concurrent.CountDownLatch until) {
		java.util.concurrent.CountDownLatch reached = new java.util.concurrent.CountDownLatch(1);
		door.refuses = call -> {
			if (which.apply(call)) {
				reached.countDown();
				try {
					until.await(20, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			return null;
		};
		return reached;
	}

	private void closedWhileRunning(String at, boolean abort) throws Exception {
		String ann = jwt("platform", "ann", 300);
		String bob = jwt("platform", "bob", 300);
		var go = new java.util.concurrent.CountDownLatch(1);
		door.calls.clear();
		try (AclPool pool = service().maxSize(1).build()) {
			Connection a = pool.getConnection(ActAs.token(ann));
			Statement s = a.createStatement();
			var reached = hold(call -> call.what().startsWith(at) && ann.equals(call.user()), go);
			var running = CompletableFuture.supplyAsync(() -> meaning(() -> s.executeQuery("SELECT annsecret")));
			assertTrue(reached.await(10, TimeUnit.SECONDS));
			long started = System.nanoTime();
			if (abort) {
				a.abort(Runnable::run);
			} else {
				a.close();
			}
			try (Connection b = pool.getConnection(ActAs.token(bob))) {
				assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "the running call kept its place");
				go.countDown();
				assertEquals(PoolError.CLOSED, running.get(20, TimeUnit.SECONDS));
				assertEquals(bob, who(b));
			}
			String session = door.of("prepare SELECT annsecret").get(0).session();
			for (Call call : door.calls) {
				if (call.what().contains("annsecret")) {
					assertEquals(ann, call.user(), at + ": " + call.what());
				}
				assertFalse(call.session().equals(session) && bob.equals(call.user()), "the session was handed on");
			}
		} finally {
			go.countDown();
		}
	}

	@Test
	void aLeaseClosedWhileItsCallRunsHandsNothingOn() throws Exception {
		for (String at : List.of("prepare", "info", "stream")) {
			closedWhileRunning(at, false);
			closedWhileRunning(at, true);
		}
	}

	/** ann's call waits for the pool's bearer; her lease ends and bob's begins before it comes. */
	@Test
	void aCallThatWaitsForTheBearerIsNobodyElses() throws Exception {
		var slow = new java.util.concurrent.atomic.AtomicBoolean();
		var reached = new java.util.concurrent.CountDownLatch(1);
		var go = new java.util.concurrent.CountDownLatch(1);
		Credential bearer = Credential.from("x", () -> {
			if (slow.get()) {
				reached.countDown();
				go.await(20, TimeUnit.SECONDS);
			}
			return jwt("cluster", "pod", slow.get() ? 300 : 2);
		});
		try (AclPool pool = builder().workload(bearer).maxSize(1).build()) {
			Connection a = pool.getConnection(ActAs.token(jwt("platform", "ann", 300)));
			Statement s = a.createStatement();
			Thread.sleep(2_100);
			slow.set(true);
			var running = CompletableFuture.supplyAsync(() -> meaning(() -> s.executeQuery("SELECT annsecret")));
			assertTrue(reached.await(10, TimeUnit.SECONDS));
			a.close();
			go.countDown();
			try (Connection b = pool.getConnection(ActAs.token(jwt("platform", "bob", 300)))) {
				assertEquals(PoolError.CLOSED, running.get(20, TimeUnit.SECONDS));
				who(b);
			}
			assertTrue(door.calls.stream().noneMatch(call -> call.what().contains("annsecret")), door.calls::toString);
		}
	}

	@Test
	void whatIsKeptFromALeaseMakesNoCall() throws Exception {
		try (AclPool pool = service().maxSize(1).build()) {
			Connection a = pool.getConnection(ActAs.token(jwt("platform", "ann", 300)));
			var meta = a.getMetaData();
			Statement s = a.createStatement();
			a.close();
			for (boolean bob : new boolean[] {false, true}) {
				Connection b = bob ? pool.getConnection(ActAs.token(jwt("platform", "bob", 300))) : null;
				door.calls.clear();
				assertEquals(PoolError.CLOSED, meaning(meta::getCatalogs));
				assertEquals(PoolError.CLOSED, meaning(meta::getDatabaseProductVersion));
				assertSame(a, s.getConnection(), "a statement's connection is the lease that made it");
				assertSame(a, meta.getConnection());
				s.close();
				assertTrue(door.calls.isEmpty(), door.calls::toString);
				if (bob) {
					b.close();
				}
			}
		}
	}

	@Test
	void aTokenNoHeaderCarriesIsRefused() throws Exception {
		try (AclPool pool = service().maxSize(1).build()) {
			door.calls.clear();
			for (String end : List.of("\n", "\t", " ", "\u007f", "\u00e9")) {
				String token = jwt("platform", "ann", 300) + end;
				assertEquals(PoolError.USER_TOKEN, meaning(() -> pool.getConnection(ActAs.token(token))));
			}
			assertEquals(PoolError.USER_TOKEN,
			    meaning(() -> pool.getConnection(ActAs.token(jwt("platform", "ann", -5)))), "an expired one");
			assertTrue(door.of("prepare").isEmpty());
		}
	}

	@Test
	void aSessionChangedBySqlEndsWithTheLease() throws Exception {
		for (String sql : List.of("SELECT 1; BEGIN", "SET threads = 1", "CREATE TEMP TABLE t AS SELECT 1", "ROLLBACK")) {
			assertTrue(AclSql.mayChangeSession(sql), sql);
		}
		for (String sql : List.of("SELECT ';BEGIN'", "-- why\n (select 1);", "WITH a AS (SELECT 1) FROM a", "copy t to 'x'")) {
			assertFalse(AclSql.mayChangeSession(sql), sql);
		}
		try (AclPool pool = service().maxSize(1).build()) {
			try (Connection own = pool.getConnection(); Statement s = own.createStatement()) {
				s.execute("SET threads = 1");
			}
			try (Connection a = pool.getConnection(ActAs.token(jwt("platform", "ann", 300)))) {
				who(a);
			}
			assertEquals(2, pool.stats().opened());
		}
	}

	@Test
	void aCloseTheNodeDoesNotAnswerEnds() throws Exception {
		var go = new java.util.concurrent.CountDownLatch(1);
		try (AclPool pool = service().maxSize(1).build()) {
			Connection a = pool.getConnection();
			a.prepareStatement("SELECT 1");
			hold(call -> call.what().equals("close"), go);
			long started = System.nanoTime();
			a.close();
			assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(15));
			assertEquals(0, pool.stats().leased());
			assertEquals(0, pool.stats().idle(), "a session that did not close its statement is not handed on");
		} finally {
			go.countDown();
		}
	}

	@Test
	void aProviderThatIsDownIsAskedOnceForAllWhoWait() throws Exception {
		var down = new java.util.concurrent.atomic.AtomicBoolean();
		var asked = new AtomicInteger();
		Credential bearer = Credential.from("x", () -> {
			if (down.get()) {
				asked.incrementAndGet();
				Thread.sleep(1_000);
				throw new java.io.IOException("down");
			}
			return jwt("cluster", "pod", 2);
		});
		try (AclPool pool = builder().workload(bearer).maxSize(5).build()) {
			Thread.sleep(2_100);
			down.set(true);
			var threads = java.util.concurrent.Executors.newFixedThreadPool(5);
			var all = new ArrayList<CompletableFuture<Void>>();
			for (int i = 0; i < 5; i++) {
				all.add(CompletableFuture.runAsync(() -> assertThrows(SQLException.class, () -> {
					try (Connection c = pool.getConnection()) {
						who(c);
					}
				}), threads));
			}
			for (var each : all) {
				each.get(20, TimeUnit.SECONDS);
			}
			threads.shutdown();
			assertTrue(asked.get() <= 2, "asked " + asked.get() + " times");
		}
	}

	@Test
	void anInterruptedCallerCostsNoSession() throws Exception {
		try (AclPool pool = service().maxSize(3).build()) {
			List<Connection> all = List.of(pool.getConnection(), pool.getConnection(), pool.getConnection());
			for (Connection c : all) {
				who(c);
			}
			String gone = door.of("stream").get(2).session();
			all.get(0).close();
			all.get(1).close();
			door.refuses = call -> gone.equals(call.session())
			    ? CallStatus.UNAVAILABLE.withDescription("x").toRuntimeException()
			    : null;
			assertEquals(PoolError.SESSION_LOST, meaning(() -> who(all.get(2))));
			all.get(2).close();
			Thread.currentThread().interrupt();
			try {
				assertEquals(PoolError.TIMEOUT, meaning(pool::getConnection));
			} finally {
				assertTrue(Thread.interrupted());
			}
			assertEquals(2, pool.stats().idle());
			assertEquals(1, pool.stats().replaced());
		}
	}

	@Test
	void anAffinityToTheUsersSession() throws Exception {
		for (boolean affinity : new boolean[] {true, false}) {
			door.calls.clear();
			try (AclPool pool = service().maxSize(3).affinity(affinity).build()) {
				List<Connection> all = new ArrayList<>();
				for (String user : List.of("a", "b", "c")) {
					Connection c = pool.getConnection(ActAs.token(jwt("platform", user, 300)));
					who(c);
					all.add(c);
				}
				for (Connection c : all) {
					c.close();
				}
				for (String user : List.of("c", "a", "a", "b", "c", "a", "a", "b")) {
					try (Connection c = pool.getConnection(ActAs.token(jwt("platform", user, 300)))) {
						who(c);
					}
				}
				long pairs = door.of("stream").stream()
				                 .map(c -> PoolTokens.User.of(c.user).subject() + c.session).distinct().count();
				assertEquals(affinity, pairs == 3, "sessions per user: " + pairs);
			}
		}
	}

	@Test
	void aLeaseIsWaitedFor() throws Exception {
		AclPool pool = service().maxSize(1).connectionTimeout(Duration.ofMillis(100)).build();
		Connection held = pool.getConnection();
		assertEquals(PoolError.TIMEOUT, meaning(pool::getConnection));
		pool.close();
		assertEquals(PoolError.CLOSED, meaning(pool::getConnection));
		assertEquals("null", who(held), "a lease outlives the pool's close");
		held.close();
		assertEquals(1, door.of("end").size());
		try (AclPool other = service().maxSize(1).build()) {
			Connection first = other.getConnection();
			CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> {
				try (Connection c = other.getConnection()) {
					return who(c);
				} catch (SQLException e) {
					return e.toString();
				}
			});
			Thread.sleep(100);
			first.close();
			assertEquals("null", second.get(10, TimeUnit.SECONDS));
			assertEquals(1, other.stats().waitedAcquires());
		}
	}

	@Test
	void aLostSessionIsReplacedAndItsSiblingsAsked() throws Exception {
		try (AclPool pool = service().maxSize(3).build()) {
			Connection a = pool.getConnection();
			who(a);
			Connection b = pool.getConnection();
			who(b);
			b.close();
			List<String> gone = door.of("stream").stream().map(Call::session).toList();
			door.refuses = c -> gone.contains(c.session)
			                        ? CallStatus.UNAVAILABLE.withDescription("acl: node is draining").toRuntimeException()
			                        : null;
			PoolError error = meaning(() -> who(a));
			assertEquals(PoolError.DRAINING, error);
			assertTrue(error.isSessionLost());
			a.close();
			who1(pool);
			assertEquals(2, pool.stats().replaced());
			assertEquals(1, pool.stats().total());
		}
	}

	@Test
	void whatTheNodeRefusesMeans() throws Exception {
		try (AclPool pool = service().build(); Connection c = pool.getConnection()) {
			Map<String, PoolError> texts = new java.util.LinkedHashMap<>();
			texts.put("acl: act_as: the user's token is refused", PoolError.USER_TOKEN);
			texts.put("acl: act_as: this pool may act for none of the user's roles", PoolError.ACT_AS);
			texts.put("acl: no select on sales.orders", null);
			texts.put("acl: Binder Error: acl: act_as - a statement run for a user is one statement: BEGIN",
			    PoolError.SESSION_STATE);
			for (Map.Entry<String, PoolError> text : texts.entrySet()) {
				door.refuses = call -> CallStatus.UNAUTHORIZED.withDescription(text.getKey()).toRuntimeException();
				SQLException e = assertThrows(SQLException.class, () -> who(c));
				assertEquals(text.getValue(), PoolError.of(new RuntimeException("a framework's", e)), text.getKey());
			}
			door.refuses = call -> null;
			assertEquals(0, pool.stats().replaced());
		}
	}

	@Test
	void theIdentityProviderIsChosenOnlyWhenThereIsOne() throws Exception {
		Discovery two = config -> List.of(issuer("a", true), issuer("b", true));
		SQLException e = assertThrows(SQLException.class, () -> service().signIns(two, null).build());
		assertEquals(PoolError.IDP_NOT_CHOSEN, PoolError.of(e));
		assertTrue(e.getMessage().contains("a (") && e.getMessage().contains("b ("), e.getMessage());
		service().signIns(two, null).issuer("b").build().close();
		assertThrows(SQLException.class, () -> service().signIns(two, null).issuer("c").build());
	}

	@Test
	void idleSessionsAreAskedAndTheMinimumKept() throws Exception {
		try (AclPool pool = service().minSize(2).maxSize(3).healthCheckPeriod(Duration.ofMillis(200))
		                        .maxIdle(Duration.ofMillis(200)).build()) {
			List<Connection> all = List.of(pool.getConnection(), pool.getConnection(), pool.getConnection());
			for (Connection c : all) {
				c.close();
			}
			int touched = door.of("touch").size();
			Thread.sleep(1000);
			assertEquals(2, pool.stats().total());
			assertTrue(door.of("touch").size() > touched);
			assertEquals(0, pool.stats().replaced());
		}
	}

	@Test
	void nothingPrintsACredential() throws Exception {
		String ann = jwt("platform", "ann", 300);
		assertFalse((ActAs.token(ann) + "" + file("secret", "s3cret")).contains("s3cret"));
		assertFalse(ActAs.token(ann).toString().contains(ann));
		door.refuses = c -> "stream".equals(c.what) ? CallStatus.INTERNAL.withDescription("failed").toRuntimeException() : null;
		try (AclPool pool = service().build(); Connection c = pool.getConnection(ActAs.token(ann))) {
			java.io.StringWriter out = new java.io.StringWriter();
			assertThrows(SQLException.class, () -> who(c)).printStackTrace(new java.io.PrintWriter(out));
			assertFalse(out.toString().contains(ann) || out.toString().contains("s3"), out.toString());
		}
		assertThrows(SQLException.class, () -> AclPool.builder("jdbc:acl://h:1?token=x").workload(Credential.env("X")).build());
	}
}
