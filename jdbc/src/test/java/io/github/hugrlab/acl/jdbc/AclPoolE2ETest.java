package io.github.hugrlab.acl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** The pool on the node and Keycloak of dev/clients-e2e.sh. */
@EnabledIfEnvironmentVariable(named = "ACL_E2E_WORK", matches = ".+")
@Timeout(120)
class AclPoolE2ETest {
	private static final Path WORK = Path.of(String.valueOf(System.getenv("ACL_E2E_WORK")));
	private static final String KC = System.getenv("ACL_E2E_KC");
	private static final String TENANTS = "SELECT string_agg(DISTINCT tenant, ',' ORDER BY tenant) FROM sales.orders";

	private static AclPool.Builder builder() {
		return AclPool.builder(System.getenv("ACL_E2E_URI").replace("grpc+tls://", "jdbc:acl://"))
		    .property("tlsRootCerts", WORK.resolve("node.crt").toString()).issuer("platform").maxSize(2);
	}

	private static Credential secret(String name) {
		return Credential.file(WORK.resolve(name + ".secret"));
	}

	private static AclPool.Builder service() {
		return builder().clientCredentials("pool", secret("pool"));
	}

	private static String grant(String realm, String... pairs) throws Exception {
		Map<String, String> form = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			form.put(pairs[i], pairs[i + 1]);
		}
		return Http.postForm(KC + "/realms/" + realm + "/protocol/openid-connect/token", form).text("access_token");
	}

	private static ActAs user(String name, String client) throws Exception {
		return ActAs.token(grant("e2e", "grant_type", "password", "client_id", client, "username", name, "password",
		    name + "-pass", "scope", "openid"));
	}

	private static ActAs user(String name) throws Exception {
		return user(name, "desktop");
	}

	/** The workload's token where the kubelet would write it. */
	private static Credential pod(String audience) throws Exception {
		String token = grant("cluster", "grant_type", "client_credentials", "client_id", "workload", "client_secret",
		    Files.readString(WORK.resolve("workload.secret")).trim(), "scope", audience);
		Path path = WORK.resolve(audience + ".jwt");
		Files.deleteIfExists(path);
		Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		Files.writeString(path, token);
		return Credential.file(path);
	}

	private static String tenants(Connection c) throws SQLException {
		try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(TENANTS)) {
			rs.next();
			return rs.getString(1);
		}
	}

	private static String tenants(AclPool pool, ActAs user) throws SQLException {
		try (Connection c = pool.getConnection(user)) {
			return tenants(c);
		}
	}

	private static PoolError meaning(org.junit.jupiter.api.function.Executable call) {
		return PoolError.of(assertThrows(SQLException.class, call));
	}

	@Test
	void everyPrincipalActsForUsers() throws Exception {
		Map<String, AclPool.Builder> principals = Map.of("a workload", builder().workload(pod("for-node")),
		    "client credentials", service(), "a client's assertion", builder().clientAssertion("pool-federated", pod("for-idp")),
		    "a native user", builder().nativeUser("nativepool", secret("native")));
		for (Map.Entry<String, AclPool.Builder> principal : principals.entrySet()) {
			try (AclPool pool = principal.getValue().build()) {
				assertEquals("acme", tenants(pool, user("ann")), principal.getKey());
				assertEquals("globex", tenants(pool, user("bob")), principal.getKey());
				assertEquals("acme", tenants(pool, user("ann")), principal.getKey());
				assertEquals(1, pool.stats().opened(), principal.getKey());
			}
		}
	}

	@Test
	void usersTokensAreExchanged() throws Exception {
		try (AclPool pool = service().exchange("hugr").build()) {
			assertEquals("acme", tenants(pool, user("ann", "mcp-front")));
			ActAs platforms = user("ann"); // not the pool's to exchange
			assertEquals(PoolError.EXCHANGE, meaning(() -> pool.getConnection(platforms)));
		}
		try (AclPool pool = builder().workload(pod("for-node")).exchange("hugr")
		                        .exchangeAsAssertion("pool-federated", pod("for-idp")).build()) {
			assertEquals("globex", tenants(pool, user("bob", "mcp-front")));
		}
		assertEquals(PoolError.IDP_NOT_CHOSEN,
		    meaning(() -> AclPool.builder(System.getenv("ACL_E2E_URI").replace("grpc+tls://", "jdbc:acl://"))
		                      .property("tlsRootCerts", WORK.resolve("node.crt").toString())
		                      .clientCredentials("pool", secret("pool")).build()));
	}

	@Test
	void statementsOfAUser() throws Exception {
		try (AclPool pool = service().build(); Connection c = pool.getConnection(user("ann"))) {
			try (PreparedStatement s =
			         c.prepareStatement("SELECT id FROM sales.orders WHERE amount < ? AND ? IS NULL ORDER BY id")) {
				s.setInt(1, 50);
				s.setNull(2, Types.INTEGER);
				List<Integer> ids = new ArrayList<>();
				try (ResultSet rs = s.executeQuery()) {
					while (rs.next()) {
						ids.add(rs.getInt(1));
					}
				}
				assertEquals(List.of(0, 2, 4), ids);
			}
			try (Statement s = c.createStatement()) {
				assertEquals(1, s.executeUpdate("INSERT INTO sales.orders (id, tenant, amount) VALUES (950, 'acme', 1)"));
				assertEquals(1, s.executeUpdate("DELETE FROM sales.orders WHERE id = 950"));
				SQLException e = assertThrows(SQLException.class, () -> s.execute("CREATE TEMP TABLE x AS SELECT 1"));
				assertNull(PoolError.of(e), e.toString());
				ResultSet rs = s.executeQuery("SELECT id, pad FROM sales.big"); // left in the middle
				assertTrue(rs.next());
			}
			assertEquals("acme", tenants(c));
			try (ResultSet rs = c.getMetaData().getTables("sales", null, "%", null)) {
				List<String> tables = new ArrayList<>();
				while (rs.next()) {
					tables.add(rs.getString("TABLE_NAME"));
				}
				assertEquals(List.of("big", "orders"), tables, "the user's catalog");
			}
		}
	}

	@Test
	void whatIsRefused() throws Exception {
		try (AclPool pool = service().build()) {
			try (Connection c = pool.getConnection()) {
				SQLException e = assertThrows(SQLException.class, () -> tenants(c));
				assertNull(PoolError.of(e), "the pool's own rights: " + e);
			}
			assertEquals(PoolError.ACT_AS, meaning(() -> tenants(pool, user("eve"))));
			String token = grant("e2e", "grant_type", "password", "client_id", "desktop", "username", "ann", "password",
			    "ann-pass", "scope", "openid");
			String forged = token.substring(0, token.length() - 6) + "AAAAAA";
			SQLException e = assertThrows(SQLException.class, () -> tenants(pool, ActAs.token(forged)));
			assertEquals(PoolError.USER_TOKEN, PoolError.of(e));
			assertFalse(String.valueOf(e.getMessage()).contains(forged.substring(0, 40)));
			assertEquals(0, pool.stats().replaced());
		}
	}

	@Test
	void aKilledSessionIsReplaced() throws Exception {
		ActAs ann = user("ann");
		try (AclPool pool = service().build()) {
			assertEquals("acme", tenants(pool, ann));
			Files.writeString(WORK.resolve("admin"), "SELECT acl_session_kill(id) FROM (SELECT unnest(regexp_extract_all("
			                                         + "acl_sessions(), '\"id\":\"([^\"]+)\"', 1)) AS id);\n",
			    StandardOpenOption.WRITE);
			Thread.sleep(500);
			try {
				tenants(pool, ann);
			} catch (SQLException e) {
				assertEquals(PoolError.SESSION_LOST, PoolError.of(e), e.toString());
			}
			assertEquals("acme", tenants(pool, ann));
		}
	}

	@Test
	void theBearerIsRenewed() throws Exception {
		ActAs ann = user("ann");
		try (AclPool pool = builder().clientCredentials("pool-brief", secret("pool-brief")).build()) {
			for (int i = 0; i < 9; i++) { // two lives of its token
				assertEquals("acme", tenants(pool, ann));
				Thread.sleep(1000);
			}
			assertEquals(1, pool.stats().opened());
		}
	}

	@Test
	void manyUsersAtOnce() throws Exception {
		ActAs ann = user("ann");
		ActAs bob = user("bob");
		ExecutorService threads = Executors.newFixedThreadPool(12);
		try (AclPool pool = service().maxSize(4).build()) {
			List<Future<Boolean>> read = new ArrayList<>();
			for (int i = 0; i < 80; i++) {
				boolean first = i % 2 == 0;
				read.add(threads.submit(() -> tenants(pool, first ? ann : bob).equals(first ? "acme" : "globex")));
			}
			for (Future<Boolean> each : read) {
				assertTrue(each.get());
			}
			assertTrue(pool.stats().opened() <= 4);
		} finally {
			threads.shutdown();
		}
	}
}
