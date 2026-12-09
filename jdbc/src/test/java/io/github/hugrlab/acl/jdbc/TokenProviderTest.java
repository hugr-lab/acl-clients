package io.github.hugrlab.acl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TokenProviderTest {
	/** The node's password sign-in (spec 014): alice/secret and carol/secret sign in; each call is recorded. */
	static final class FakeDoor implements DoorSignIn {
		final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
		final java.util.concurrent.atomic.AtomicInteger minted = new java.util.concurrent.atomic.AtomicInteger();
		long lifetime = 3600;

		@Override
		public String signIn(AclConfig config) throws AuthException {
			calls.add(config.user);
			if (!"secret".equals(config.password)) {
				throw new AuthException("the node refused the sign-in of " + config.user + ": invalid user or password");
			}
			return bearer(config.user, Flows.now() + lifetime, minted.incrementAndGet());
		}

		/** A ticket-shaped bearer, `acl1.<payload>.<mac>`, its exp in the payload as the node writes it. */
		static String bearer(String user, long exp, int n) {
			String payload = "{\"u\":\"" + user + "\",\"exp\":" + exp + ",\"n\":" + n + "}";
			return "acl1." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
			    payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".mac";
		}
	}

	FakeIdp idp;
	FakeDoor door;
	TestInteraction ui;
	TokenProvider provider;

	@BeforeEach
	void start() throws IOException {
		TokenCache.clearMemory();
		idp = new FakeIdp();
		door = new FakeDoor();
		ui = new TestInteraction();
		provider = new TokenProvider(idp.discovery(), door, ui);
		Flows.slowDownStepMillis = 10;
	}

	@AfterEach
	void stop() {
		idp.close();
	}

	private AclConfig config(String... kv) throws SQLException {
		Properties p = new Properties();
		for (int i = 0; i < kv.length; i += 2) {
			p.setProperty(kv[i], kv[i + 1]);
		}
		return AclConfig.parse("jdbc:acl://door:32800", p);
	}

	@Test
	void browserSignInWithPkce() throws SQLException {
		String token = provider.acquire(config("flow", "authcode", "loginTimeout", "10"));
		assertTrue(token.startsWith("at-"));
		assertEquals(List.of("authcode"), idp.grants, "the code was redeemed with the verifier it was issued for");
		assertEquals(1, ui.browsersOpened.get());
	}

	@Test
	void browserSignInRefusedByTheIdp() {
		idp.authorizeError = "access_denied";
		AuthException e = assertThrows(AuthException.class,
		    () -> provider.acquire(config("flow", "authcode", "loginTimeout", "10")));
		assertTrue(e.getMessage().contains("access_denied"), e.getMessage());
		assertEquals("28000", e.getSQLState());
	}

	@Test
	void browserSignInNobodyCompletesTimesOut() {
		ui.follow = false;
		AuthException e = assertThrows(AuthException.class,
		    () -> provider.acquire(config("flow", "authcode", "loginTimeout", "1")));
		assertTrue(e.getMessage().contains("not completed within 1 s"), e.getMessage());
	}

	@Test
	void deviceSignInPollsUntilApproved() throws SQLException {
		idp.devicePending = 2;
		String token = provider.acquire(config("flow", "device"));
		assertTrue(token.startsWith("at-"));
		assertEquals(List.of("ABCD-EFGH"), ui.deviceCodes);
		assertEquals(3, idp.devicePolls.get(), "two pending answers, then the token");
		assertTrue(ui.deviceClosed, "the code is taken off the screen when the sign-in ends");
	}

	@Test
	void deviceSignInSlowsDownWhenAsked() throws SQLException {
		idp.devicePending = 0;
		idp.deviceError = "slow_down";
		Thread flip = new Thread(() -> {
			try {
				Thread.sleep(100);
			} catch (InterruptedException ignored) {
			}
			idp.deviceError = null;
		});
		flip.start();
		assertTrue(provider.acquire(config("flow", "device")).startsWith("at-"));
	}

	@Test
	void deviceSignInDenied() {
		idp.deviceError = "access_denied";
		AuthException e = assertThrows(AuthException.class, () -> provider.acquire(config("flow", "device")));
		assertTrue(e.getMessage().contains("access_denied"), e.getMessage());
		assertTrue(ui.deviceClosed);
	}

	@Test
	void autoWithoutBrowserFallsBackToDevice() throws SQLException {
		ui.browser = false;
		idp.devicePending = 0;
		provider.acquire(config());
		assertEquals(List.of("device"), idp.grants);
	}

	@Test
	void passwordAndItsRefusal() throws SQLException {
		assertTrue(provider.acquire(config("user", "alice", "password", "secret")).startsWith("acl1."));
		assertEquals(List.of("alice"), door.calls, "the password goes to the node");
		assertTrue(idp.grants.isEmpty(), "the driver runs no password grant at the IdP");
		AuthException e = assertThrows(AuthException.class,
		    () -> provider.acquire(config("user", "bob", "password", "wrong")));
		assertTrue(e.getMessage().contains("the node refused the sign-in of bob"), e.getMessage());
		assertTrue(!e.getMessage().contains("wrong"), "the password is never in a message");
	}

	@Test
	void aPasswordSignInNeedsNoIssuerNorDiscovery() throws SQLException {
		TokenProvider blind = new TokenProvider(c -> {
			throw new IOException("no discovery here");
		}, door, ui);
		assertTrue(blind.acquire(config("user", "alice", "password", "secret")).startsWith("acl1."));
		assertTrue(blind.acquire(config("issuer", "https://other/realms/x", "user", "carol", "password", "secret"))
		               .startsWith("acl1."),
		    "the node picks the account: a named issuer is the browser's and device's");
		assertEquals(List.of("alice", "carol"), door.calls);
	}

	@Test
	void theNodesBearerIsKeptUntilItsExp() throws SQLException {
		String first = provider.acquire(config("user", "alice", "password", "secret"));
		assertEquals(first, provider.acquire(config("user", "alice", "password", "secret")));
		assertEquals(List.of("alice"), door.calls, "one password check at the node for both connections");
		door.lifetime = 10; // under the margin: never handed out again
		TokenCache.clearMemory();
		String short1 = provider.acquire(config("user", "alice", "password", "secret"));
		String short2 = provider.acquire(config("user", "alice", "password", "secret"));
		assertTrue(!short1.equals(short2), "a bearer about to expire is not reused");
		assertEquals(3, door.calls.size());
		assertEquals(0, Tokens.ofBearer("opaque-token").expiresAt(), "a bearer without a readable exp is not kept");
	}

	@Test
	void aBearerEarnedWithoutTheCertificateCheckIsNotReusedWithIt() throws SQLException {
		String unchecked = provider.acquire(config("user", "alice", "password", "secret", "disableCertificateVerification",
		    "true"));
		String checked = provider.acquire(config("user", "alice", "password", "secret"));
		assertTrue(!unchecked.equals(checked), "the checked connection signs in again, over the checked channel");
		assertEquals(List.of("alice", "alice"), door.calls);
	}

	@Test
	void eachAccountKeepsItsOwnBearer() throws SQLException {
		String native1 = provider.acquire(config("user", "alice", "password", "secret", "account", "native"));
		String idp = provider.acquire(config("user", "alice", "password", "secret", "account", "idp"));
		String idpNamed = provider.acquire(config("user", "alice", "password", "secret", "account", "idp", "issuer", "kc"));
		assertTrue(!native1.equals(idp) && !idp.equals(idpNamed), "one name, three accounts: three sign-ins");
		assertEquals(native1, provider.acquire(config("user", "alice", "password", "secret", "account", "native")));
		assertEquals(3, door.calls.size());
		assertThrows(SQLException.class, () -> config("account", "someone"));
	}

	@Test
	void anUnreachableDoorIsTheSignInsError() {
		TokenProvider down = new TokenProvider(idp.discovery(), c -> {
			throw new IOException("the door at door:32800 did not answer the sign-in: UNAVAILABLE");
		}, ui);
		AuthException e = assertThrows(AuthException.class,
		    () -> down.acquire(config("user", "alice", "password", "secret")));
		assertTrue(e.getMessage().contains("did not answer the sign-in"), e.getMessage());
	}

	@Test
	void aCachedTokenIsReusedAcrossConnections() throws SQLException {
		String first = provider.acquire(config("flow", "authcode"));
		String second = provider.acquire(config("flow", "authcode"));
		assertEquals(first, second);
		assertEquals(1, ui.browsersOpened.get(), "one browser sign-in for both connections");
	}

	@Test
	void anExpiredTokenIsRefreshedSilently() throws SQLException {
		idp.accessLifetime = 1; // under the margin: never handed out again
		String first = provider.acquire(config("flow", "authcode"));
		String second = provider.acquire(config("flow", "authcode"));
		assertTrue(!first.equals(second));
		assertEquals(List.of("authcode", "refresh"), idp.grants);
		String third = provider.acquire(config("flow", "authcode"));
		assertEquals(List.of("authcode", "refresh", "refresh"), idp.grants,
		    "the refresh token survives a refresh answer that carries none");
		assertTrue(!third.equals(second));
		assertEquals(1, ui.browsersOpened.get());
	}

	@Test
	void aRefusedRefreshSignsInAgain() throws SQLException {
		idp.accessLifetime = 1;
		provider.acquire(config("flow", "authcode"));
		idp.refuseRefresh = true;
		provider.acquire(config("flow", "authcode"));
		assertEquals(List.of("authcode", "refresh", "authcode"), idp.grants);
		assertEquals(2, ui.browsersOpened.get());
	}

	@Test
	void aWrongPasswordNeverGetsTheCachedToken() throws SQLException {
		provider.acquire(config("user", "alice", "password", "secret"));
		AuthException e = assertThrows(AuthException.class,
		    () -> provider.acquire(config("user", "alice", "password", "guess")));
		assertTrue(e.getMessage().contains("invalid user or password"), e.getMessage());
		assertEquals(List.of("alice", "alice"), door.calls, "the node judged the second password");
	}

	@Test
	void aPasswordSignInNeverReachesTheFileCache(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("tokens.json");
		provider.acquire(config("user", "alice", "password", "secret", "tokenCache", "file", "tokenCacheFile",
		    file.toString()));
		assertTrue(!Files.exists(file), "nothing derived from a password is written to disk");
	}

	@Test
	void theCacheKeepsSignInsApart() throws SQLException {
		provider.acquire(config("user", "alice", "password", "secret"));
		provider.acquire(config("user", "carol", "password", "secret"));
		provider.acquire(config("user", "alice", "password", "secret"));
		assertEquals(List.of("alice", "carol"), door.calls,
		    "carol never gets alice's bearer; alice's second connection reuses hers");
	}

	@Test
	void noCacheMeansEveryConnectionSignsIn() throws SQLException {
		provider.acquire(config("user", "alice", "password", "secret", "tokenCache", "none"));
		provider.acquire(config("user", "alice", "password", "secret", "tokenCache", "none"));
		assertEquals(2, door.calls.size());
	}

	@Test
	void concurrentConnectionsShareOneBrowserSignIn() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			List<Future<String>> all = pool.invokeAll(List.of(() -> provider.acquire(config("flow", "authcode")),
			    () -> provider.acquire(config("flow", "authcode")), () -> provider.acquire(config("flow", "authcode")),
			    () -> provider.acquire(config("flow", "authcode"))));
			String first = all.get(0).get();
			for (Future<String> f : all) {
				assertEquals(first, f.get());
			}
		} finally {
			pool.shutdown();
		}
		assertEquals(1, ui.browsersOpened.get());
	}

	@Test
	void theFileCacheSurvivesTheProcessAndOnlyItsOwnerReadsIt(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("sub").resolve("tokens.json");
		String first = provider.acquire(config("flow", "authcode", "tokenCache", "file", "tokenCacheFile", file.toString()));
		TokenCache.clearMemory(); // a new DBeaver process
		String second = provider.acquire(config("flow", "authcode", "tokenCache", "file", "tokenCacheFile", file.toString()));
		assertEquals(first, second);
		assertEquals(1, ui.browsersOpened.get());
		if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
		}
	}

	@Test
	void aTokenIsUsedAsGiven() throws SQLException {
		assertEquals("raw-jwt", provider.acquire(config("token", "raw-jwt")));
		assertTrue(idp.grants.isEmpty());
		assertThrows(AuthException.class, () -> provider.acquire(config("flow", "token")));
	}

	@Test
	void theIssuerIsTheDoorsUnlessNamed() throws SQLException {
		AuthException e = assertThrows(AuthException.class,
		    () -> provider.acquire(config("flow", "authcode", "issuer", "https://other/realms/x")));
		assertTrue(e.getMessage().contains("does not trust"), e.getMessage());
		provider.acquire(config("flow", "authcode", "issuer", idp.issuer + "/"));
		assertEquals(List.of("authcode"), idp.grants, "a trailing slash names the same issuer");
	}

	@Test
	void withoutDiscoveryTheConnectionNamesIssuerAndClient() throws SQLException {
		TokenProvider blind = new TokenProvider(c -> {
			throw new IOException("no discovery here");
		}, door, ui);
		AuthException e = assertThrows(AuthException.class, () -> blind.acquire(config("flow", "authcode")));
		assertTrue(e.getMessage().contains("set the issuer and clientId"), e.getMessage());
		blind.acquire(config("flow", "authcode", "issuer", idp.issuer, "clientId", FakeIdp.CLIENT));
		assertEquals(List.of("authcode"), idp.grants);
	}

	@Test
	void anUntrustedDoorIsNotADiscoveryProblem() {
		UntrustedDoorException untrustedDoor = new UntrustedDoorException("d", 1, new RuntimeException("io exception",
		    new javax.net.ssl.SSLHandshakeException("PKIX path building failed")));
		TokenProvider untrusted = new TokenProvider(c -> {
			throw untrustedDoor;
		}, c -> {
			throw untrustedDoor;
		}, ui);
		AuthException e = assertThrows(AuthException.class, () -> untrusted.acquire(config("flow", "authcode")));
		assertTrue(e.getMessage().contains("certificate this machine does not trust (PKIX path building failed)"),
		    e.getMessage());
		assertTrue(!e.getMessage().contains("set the issuer and clientId"), e.getMessage());
		// a named issuer does not get past it either
		assertThrows(AuthException.class,
		    () -> untrusted.acquire(config("flow", "authcode", "issuer", idp.issuer, "clientId", FakeIdp.CLIENT)));
		// nor does the node's password sign-in
		AuthException p = assertThrows(AuthException.class,
		    () -> untrusted.acquire(config("user", "alice", "password", "secret")));
		assertTrue(p.getMessage().contains("certificate this machine does not trust"), p.getMessage());
	}

	@Test
	void aCertificateFailureIsFoundInTheCauses() {
		assertTrue(UntrustedDoorException.isCertificateFailure(new RuntimeException("io exception",
		    new IllegalStateException("x", new java.security.cert.CertPathBuilderException("unable to find")))));
		assertTrue(!UntrustedDoorException.isCertificateFailure(new RuntimeException("connection refused")));
	}

	@Test
	void discoveryAnswerParses() throws IOException {
		List<DoorIssuer> issuers = FlightDiscovery.parse(("{\"issuers\":[{\"name\":\"a\",\"issuer\":\"https://a\","
		                                                  + "\"clients\":[]},"
		                                                  + "{\"name\":\"b\",\"issuer\":\"https://b\","
		                                                  + "\"token_endpoint\":\"https://b/token\","
		                                                  + "\"clients\":[{\"name\":\"desktop\",\"client_id\":\"app\","
		                                                  + "\"flows\":[\"authcode\",\"device\"]},"
		                                                  + "{\"name\":\"no-id\",\"flows\":[\"device\"]}]}]}")
		                                                     .getBytes());
		assertEquals(2, issuers.size());
		assertEquals("b", issuers.get(1).name());
		assertEquals(1, issuers.get(1).clients().size(), "a client without a client id is not one to sign in as");
		assertEquals("app", issuers.get(1).clients().get(0).clientId());
		assertTrue(issuers.get(1).clients().get(0).runs("device"));
		assertTrue(FlightDiscovery.parse(new byte[0]).isEmpty(), "an older door answers nothing");
	}

	/** Two clients of one issuer: a web app that runs the browser sign-in only, and the desktop app. */
	private TokenProvider twoClients() {
		return new TokenProvider(config -> List.of(new DoorIssuer("kc", idp.issuer, null, null, null,
		                             List.of(new DoorIssuer.DoorClient("web", "web-app", List.of("authcode")),
		                                 new DoorIssuer.DoorClient("desktop", FakeIdp.CLIENT,
		                                     List.of("authcode", "device"))))),
		    door, ui);
	}

	@Test
	void theClientIsTheFirstThatRunsTheFlow() throws SQLException {
		// device: only the desktop client runs it - the web app's id would be refused by the IdP
		twoClients().acquire(config("flow", "device", "loginTimeout", "10"));
		assertEquals(List.of("device"), idp.grants);
	}

	@Test
	void theConnectionNamesTheClient() throws SQLException {
		twoClients().acquire(config("flow", "authcode", "client", "desktop", "loginTimeout", "10"));
		assertEquals(List.of("authcode"), idp.grants);
		AuthException e = assertThrows(AuthException.class,
		    () -> twoClients().acquire(config("flow", "authcode", "client", "nosuch", "loginTimeout", "10")));
		assertTrue(e.getMessage().contains("names no client nosuch") && e.getMessage().contains("desktop"),
		    e.getMessage());
	}

	@Test
	void theConnectionNamesTheIssuerByItsName() throws SQLException {
		provider.acquire(config("flow", "authcode", "issuer", "kc"));
		assertEquals(List.of("authcode"), idp.grants);
		AuthException e = assertThrows(AuthException.class,
		    () -> provider.acquire(config("flow", "authcode", "issuer", "elsewhere")));
		assertTrue(e.getMessage().contains("does not trust the issuer elsewhere"), e.getMessage());
	}

	@Test
	void anIssuerWithoutClientsNamesTheWayOut() {
		TokenProvider bare = new TokenProvider(
		    config -> List.of(new DoorIssuer("kc", idp.issuer, null, null, null, List.of())), door, ui);
		AuthException e = assertThrows(AuthException.class, () -> bare.acquire(config("flow", "authcode")));
		assertTrue(e.getMessage().contains("set the clientId property"), e.getMessage());
	}
}
