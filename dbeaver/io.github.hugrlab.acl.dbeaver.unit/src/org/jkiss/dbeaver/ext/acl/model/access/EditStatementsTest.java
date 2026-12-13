package org.jkiss.dbeaver.ext.acl.model.access;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jkiss.dbeaver.DBException;
import org.junit.Test;

/**
 * Spec 008.1: what each editor composes - the create statement with only the clauses filled, one statement per changed
 * property (none when nothing changed), the drop; names by spec 116 (case, spaces, `.` and `"` in a part, reserved
 * words). The same statements run against the dev node in the live tests.
 */
public class EditStatementsTest {
	private static Map<String, Object> row(Object... kv) {
		Map<String, Object> out = new HashMap<>();
		for (int i = 0; i + 1 < kv.length; i += 2) {
			out.put((String) kv[i], kv[i + 1]);
		}
		return out;
	}

	private static Map<String, Object> caps(String... held) {
		Map<String, Object> out = new java.util.LinkedHashMap<>();
		for (String cap : AclGrammar.CAPABILITIES) {
			out.put(cap, List.of(held).contains(cap));
		}
		return out;
	}

	@Test
	public void namesAndLiterals() {
		assertEquals("analyst", AclGrammar.ident("analyst"));
		assertEquals("\"Mixed Case\"", AclGrammar.ident("Mixed Case"));
		assertEquals("\"order\"", AclGrammar.ident("order"));
		// duckdb-acl spec 150 4a: quoted as duckdb's writer quotes - every keyword (a function-only word like `full` or
		// `left` is no name bare), capitals bare - so the composer's spelling is the node's in a repair text
		assertEquals("\"full\"", AclGrammar.ident("full"));
		assertEquals("\"left\"", AclGrammar.ident("left"));
		assertEquals("\"data\"", AclGrammar.ident("data"));
		assertEquals("\"Default\"", AclGrammar.ident("Default"));
		assertEquals("Sales", AclGrammar.ident("Sales"));
		assertEquals("\"9t\"", AclGrammar.ident("9t"));
		assertEquals("\"größe\"", AclGrammar.ident("größe"));
		// a physical function's name: quoted only where the node does not read it bare
		assertEquals("system.main.upper", AclGrammar.functionPath("system.main.upper"));
		assertEquals("left", AclGrammar.functionPath("left"));
		assertEquals("\"left\".main.f", AclGrammar.functionPath("left.main.f"));
		assertEquals("\"select\"", AclGrammar.functionPath("select"));
		assertEquals("\"say \"\"hi\"\"\"", AclGrammar.ident("say \"hi\""));
		assertEquals("raw.eu.events", AclGrammar.path("raw.eu.events"));
		assertEquals("\"a.b\"", AclGrammar.path("\"a.b\""));
		assertEquals("\"My Cat\".\"Order Items\"", AclGrammar.inCatalog("My Cat", "Order Items"));
		assertEquals("'it''s'", AclGrammar.literal("it's"));
		assertEquals(" WITH (select, insert)", AclGrammar.grantCaps(Set.of("insert", "select")));
		// duckdb-acl spec 129: lineage is a capability of the node's own, written in the node's order
		assertEquals(" WITH (select, lineage, manage)", AclGrammar.grantCaps(Set.of("manage", "lineage", "select")));
		assertEquals(" CAPS '{}'", AclGrammar.grantCaps(Set.of()));
		assertEquals("", AclGrammar.grantCaps(null));
		assertEquals("'{\"select\": true, \"manage\": true}'", AclGrammar.capsJson(Set.of("manage", "select")));
		assertEquals("''", AclGrammar.capsJson(null));
	}

	@Test
	public void aRole() throws Exception {
		AclRole made = new AclRole(null, null, Map.of());
		made.markCreating();
		made.setName("Mixed Case");
		made.setDefaultClaims("tenant = 'a,b', unit = 'eu'");
		made.setComment("it's");
		assertEquals(List.of("CREATE ROLE \"Mixed Case\" CLAIMS (tenant = 'a,b', unit = 'eu')",
		                     "ALTER ROLE \"Mixed Case\" SET COMMENT 'it''s'"), made.createStatements());

		AclRole stored = new AclRole(null, null, row("role", "analyst", "comment", "old"));
		assertEquals(List.of(), stored.alterStatements(null, Set.of()));
		stored.setComment("new");
		stored.setDefaultClaims("");
		assertEquals(List.of("ALTER ROLE analyst SET CLAIMS ''", "ALTER ROLE analyst SET COMMENT 'new'"),
		             stored.alterStatements(null, Set.of("comment", "defaultClaims")));
		assertEquals(List.of("ALTER ROLE analyst SET COMMENT 'new'"), stored.alterStatements(null, Set.of("comment")));
		assertEquals(List.of("DROP ROLE analyst"), stored.dropStatements());

		// a stored claim reads back as the node's rule reads it: a name a word cannot hold double-quoted
		assertEquals("tenant = 'acme'", AclRole.claimItem("tenant", "acme"));
		assertEquals("\"custom:tenant\" = 'a''b'", AclRole.claimItem("custom:tenant", "a'b"));
		assertEquals("\"tenant id\" = 'eu-west'", AclRole.claimItem("tenant id", "eu-west"));
	}

	@Test
	public void aCatalog() throws Exception {
		AclVirtualCatalog made = new AclVirtualCatalog(null, null, Map.of());
		made.setName("My Cat");
		assertEquals(List.of("CREATE VIRTUAL CATALOG \"My Cat\""), made.createStatements());
		made.setComment("two");
		assertEquals(List.of("CREATE VIRTUAL CATALOG \"My Cat\" COMMENT 'two'"), made.createStatements());
		AclVirtualCatalog stored = new AclVirtualCatalog(null, null, row("catalog", "sales", "comment", "x"));
		assertEquals(List.of(), stored.alterStatements(null, Set.of()));
		stored.setComment("y");
		assertEquals(List.of("ALTER VIRTUAL CATALOG sales SET COMMENT 'y'"), stored.alterStatements(null, Set.of("comment")));
		assertEquals(List.of("DROP VIRTUAL CATALOG sales"), stored.dropStatements());
	}

	@Test
	public void aCatalogGrant() throws Exception {
		AclRole role = new AclRole(null, null, row("role", "Mixed Case"));
		AclCatalogGrant made = new AclCatalogGrant(null, role, Map.of());
		made.setName("sales");
		assertEquals(List.of("GRANT CATALOG sales TO ROLE \"Mixed Case\""), made.createStatements());
		made.setCapSelect(true);
		made.setCapInsert(true);
		made.setMain(true);
		made.setRls("amount > 0 AND note <> 'x'");
		// spec 011: the predicate is one literal; a catalog grant writes no COLUMNS (duckdb-acl spec 158)
		assertEquals(List.of("GRANT CATALOG sales TO ROLE \"Mixed Case\" WITH (select, insert) MAIN RLS "
		                     + "'amount > 0 AND note <> ''x'''"),
		             made.createStatements());
		made.setCapsUnstated(false);
		assertTrue(made.createStatements().get(0).contains(" CAPS '{}'"));
		made.setColumns("id, ssn = NULL");
		assertThrows("a catalog grant takes no column list", DBException.class, made::createStatements);

		AclCatalogGrant stored = new AclCatalogGrant(null, role, row("role", "analyst", "catalog", "sales", "is_main", true,
		                                                               "caps", caps("select"), "rls", "x > 1"));
		assertEquals(List.of(), stored.alterStatements(null, Set.of()));
		stored.setCapUpdate(true);
		stored.setMain(false);
		stored.setRls("");
		assertEquals(List.of("ALTER GRANT CATALOG sales TO ROLE analyst SET CAPS '{\"select\": true, \"update\": true}'",
		                     "ALTER GRANT CATALOG sales TO ROLE analyst SET MAIN false",
		                     "ALTER GRANT CATALOG sales TO ROLE analyst SET RLS ''"),
		             stored.alterStatements(null, Set.of("capUpdate", "main", "rls")));
		stored.setCapsUnstated(true);
		assertEquals(List.of("ALTER GRANT CATALOG sales TO ROLE analyst SET CAPS ''"),
		             stored.alterStatements(null, Set.of("capsUnstated")));
		assertEquals(List.of("REVOKE CATALOG sales FROM ROLE analyst"), stored.dropStatements());

		// a list an older build stored is shown and only cleared; its versions are kept (no ALTER touches them)
		AclCatalogGrant legacy = new AclCatalogGrant(null, role, row("role", "analyst", "catalog", "sales", "is_main", true,
		                                                               "columns", List.of("id", "ssn = NULL"), "versions",
		                                                               "ANY"));
		assertEquals("id, ssn = NULL", legacy.getColumns());
		assertEquals("ANY", legacy.getVersions());
		legacy.setColumns("id");
		assertThrows("a legacy list is cleared, never rewritten", DBException.class,
		             () -> legacy.alterStatements(null, Set.of("columns")));
		legacy.setColumns("");
		assertEquals(List.of("ALTER GRANT CATALOG sales TO ROLE analyst SET COLUMNS ''"),
		             legacy.alterStatements(null, Set.of("columns")));
	}

	@Test
	public void schemaAndObjectGrants() throws Exception {
		AclRole role = new AclRole(null, null, row("role", "analyst"));
		AclSchemaGrant schema = new AclSchemaGrant(null, role, row("role", "analyst", "catalog", "sales", "schema_path",
		                                                           "raw.eu", "caps", caps("select"), "inherited", true,
		                                                           "virtual_only", false, "comment", "eu"));
		assertEquals("an inherited row states no capabilities", "unstated: the catalog grant's", schema.getCaps());
		assertEquals(List.of(), schema.alterStatements(null, Set.of()));
		schema.setCapCreate(true);
		assertEquals(List.of("GRANT SCHEMA sales.raw.eu TO ROLE analyst WITH (create) COMMENT 'eu'"),
		             schema.alterStatements(null, Set.of("capCreate")));
		schema.setVirtualOnly(true);
		assertEquals(List.of("GRANT SCHEMA sales.raw.eu TO ROLE analyst WITH (create) VIRTUAL ONLY COMMENT 'eu'"),
		             schema.alterStatements(null, Set.of("virtualOnly")));
		schema.setInto("memory.staging");
		assertEquals("INTO wins over VIRTUAL ONLY (the grammar takes one)",
		             List.of("GRANT SCHEMA sales.raw.eu TO ROLE analyst WITH (create) INTO memory.staging COMMENT 'eu'"),
		             schema.alterStatements(null, Set.of("into")));
		assertEquals(List.of("REVOKE SCHEMA sales.raw.eu FROM ROLE analyst"), schema.dropStatements());

		AclObjectGrant object = new AclObjectGrant(null, role, Map.of());
		object.setCatalog("sales");
		object.setObject("\"a.b\"");
		object.setCapsUnstated(false);
		assertEquals(List.of("GRANT OBJECT sales.\"a.b\" TO ROLE analyst CAPS '{}'"), object.createStatements());
		AclObjectGrant stored = new AclObjectGrant(null, role, row("role", "analyst", "catalog", "sales", "object",
		                                                           "orders", "rls", "id > 0", "columns", test("all"),
		                                                           "masks", List.of()));
		assertEquals("NULL caps: the catalog grant's", "unstated: the catalog grant's", stored.getCaps());
		stored.setColumns("id, amount");
		assertEquals(List.of("GRANT OBJECT sales.orders TO ROLE analyst RLS 'id > 0' COLUMNS 'id, amount'"),
		             stored.alterStatements(null, Set.of("columns")));
		assertEquals(List.of("REVOKE OBJECT sales.orders FROM ROLE analyst"), stored.dropStatements());
	}

	private static Map<String, Object> test(String mode, String... names) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("mode", mode);
		out.put("names", List.of(names));
		return out;
	}

	private static Map<String, Object> mask(String column, String mask) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("column", column);
		out.put("mask", mask);
		return out;
	}

	/**
	 * Spec 011: an object grant is written whole, so a change of one property writes every one the node holds - its
	 * test, its masks and its versions read from platform.object_grants - each the user's text as one literal.
	 */
	@Test
	public void anObjectGrantWrittenAgainKeepsItsMasksAndVersions() throws Exception {
		AclRole role = new AclRole(null, null, row("role", "analyst"));
		AclObjectGrant stored = new AclObjectGrant(null, role, row("role", "analyst", "catalog", "sales", "object", "people",
		                                                           "caps", caps("select"), "rls", "id > 0",
		                                                           "columns", test("except", "salary", "Odd Name"),
		                                                           "masks", List.of(mask("ssn", "CAST('***' AS VARCHAR)"),
		                                                                            mask("left", "NULL")),
		                                                           "versions", "ANY"));
		assertEquals("* EXCLUDE (salary, \"Odd Name\")", stored.getColumns());
		assertEquals("ssn AS CAST('***' AS VARCHAR), \"left\" AS NULL", stored.getMasks());
		stored.setRls("tenant = acl_claim('tenant')");
		assertEquals(List.of("GRANT OBJECT sales.people TO ROLE analyst WITH (select) RLS 'tenant = acl_claim(''tenant'')' "
		                     + "COLUMNS '* EXCLUDE (salary, \"Odd Name\")' MASK 'ssn AS CAST(''***'' AS VARCHAR), "
		                     + "\"left\" AS NULL' VERSIONS 'ANY'"),
		             stored.alterStatements(null, Set.of("rls")));
		AclObjectGrant only = new AclObjectGrant(null, role, row("role", "analyst", "catalog", "sales", "object", "people",
		                                                         "columns", test("only", "id", "name"), "masks", List.of()));
		assertEquals("id, name", only.getColumns());
		assertEquals("", only.getMasks());
		// a mask text holding a quote or a would-be second statement stays one value
		only.setMasks("name AS '1''); DROP ROLE x; --'");
		only.setVersions("AT (VERSION => 3)");
		assertEquals(List.of("GRANT OBJECT sales.people TO ROLE analyst COLUMNS 'id, name' MASK "
		                     + "'name AS ''1''''); DROP ROLE x; --''' VERSIONS 'AT (VERSION => 3)'"),
		             only.alterStatements(null, Set.of("masks", "versions")));
	}

	/** Spec 011: a grant whose columns or masks the node could not read (NULL) is never written again - only revoked. */
	@Test
	public void anUnreadableObjectGrantIsOnlyRevoked() throws Exception {
		AclRole role = new AclRole(null, null, row("role", "analyst"));
		for (Map<String, Object> row : List.of(row("role", "analyst", "catalog", "sales", "object", "people", "masks", List.of()),
		                                       row("role", "analyst", "catalog", "sales", "object", "people", "columns",
		                                           test("all")))) {
			AclObjectGrant grant = new AclObjectGrant(null, role, row);
			assertTrue(grant.unreadable());
			grant.setRls("true");
			assertThrows(DBException.class, () -> grant.alterStatements(null, Set.of("rls")));
			assertEquals(List.of("REVOKE OBJECT sales.people FROM ROLE analyst"), grant.dropStatements());
		}
		assertFalse("a new grant reads nothing", new AclObjectGrant(null, role, Map.of()).unreadable());
		// review: a shape this does not read whole is not read - never "every column" or "no mask"
		Map<String, Object> strange = new LinkedHashMap<>();
		strange.put("mode", "some");
		strange.put("names", List.of("a"));
		Map<String, Object> noNames = new LinkedHashMap<>();
		noNames.put("mode", "only");
		noNames.put("names", List.of());
		Map<String, Object> noMask = new LinkedHashMap<>();
		noMask.put("column", "ssn");
		noMask.put("mask", null);
		for (Map<String, Object> row : List.of(
		         row("role", "analyst", "catalog", "sales", "object", "people", "columns", strange, "masks", List.of()),
		         row("role", "analyst", "catalog", "sales", "object", "people", "columns", noNames, "masks", List.of()),
		         row("role", "analyst", "catalog", "sales", "object", "people", "columns", "* EXCLUDE (ssn)", "masks",
		             List.of()),
		         row("role", "analyst", "catalog", "sales", "object", "people", "columns", test("all"), "masks",
		             List.of(noMask)),
		         row("role", "analyst", "catalog", "sales", "object", "people", "columns", test("all"), "masks",
		             "ssn AS NULL"))) {
			AclObjectGrant grant = new AclObjectGrant(null, role, row);
			assertTrue(row.toString(), grant.unreadable());
			assertThrows(DBException.class, grant::createStatements);
		}
	}

	@Test
	public void aRelation() throws Exception {
		AclVirtualCatalog catalog = new AclVirtualCatalog(null, null, row("catalog", "My Cat"));
		AclRelation table = new AclRelation(null, catalog, Map.of());
		table.setName("Order Items");
		table.setPhys("memory.main.orders");
		assertEquals(List.of("CREATE VIRTUAL TABLE \"My Cat\".\"Order Items\" AS memory.main.orders"), table.createStatements());
		table.setDeclaredColumns("id, amount, NULL AS ssn");
		table.setRls("amount > 0");
		table.setPrimaryKey("id");
		table.setComment("oi");
		table.setEnumTypes("varchar");
		assertEquals(List.of("CREATE VIRTUAL TABLE \"My Cat\".\"Order Items\" AS memory.main.orders COLUMNS (id, "
		                         + "amount, NULL AS ssn) RLS (amount > 0) PRIMARY KEY (id) COMMENT 'oi'",
		                     "ALTER VIRTUAL TABLE \"My Cat\".\"Order Items\" SET TYPES (aliases = default, enums = varchar)"),
		             table.createStatements());

		AclRelation view = new AclRelation(null, catalog, Map.of());
		view.setName("v1");
		view.setKind("view");
		view.setViewSql("SELECT id FROM memory.main.orders");
		view.setPrimaryKey("id");
		assertEquals(List.of("CREATE VIRTUAL VIEW \"My Cat\".v1 PRIMARY KEY (id) AS SELECT id FROM memory.main.orders"),
		             view.createStatements());

		AclRelation stored = new AclRelation(null, catalog, row("catalog", "sales", "name", "raw.eu.events", "form", "alias",
		                                                        "phys", "memory.raw_eu.events"));
		assertEquals(List.of(), stored.alterStatements(null, Set.of()));
		stored.setPhys("memory.raw_eu.events2");
		stored.setDeclaredColumns("");
		stored.setRls("");
		stored.setPrimaryKey("");
		stored.setComment("c");
		stored.setAliasTypes("keep");
		assertEquals(List.of("ALTER VIRTUAL TABLE sales.raw.eu.events SET PHYS memory.raw_eu.events2",
		                     "ALTER VIRTUAL TABLE sales.raw.eu.events SET COLUMNS ''",
		                     "ALTER VIRTUAL TABLE sales.raw.eu.events SET RLS ''",
		                     "ALTER VIRTUAL TABLE sales.raw.eu.events DROP PRIMARY KEY",
		                     "ALTER VIRTUAL TABLE sales.raw.eu.events SET TYPES (aliases = keep, enums = default)",
		                     "COMMENT ON VIRTUAL TABLE sales.raw.eu.events IS 'c'"),
		             stored.alterStatements(null, Set.of("comment", "aliasTypes", "primaryKey", "rls", "declaredColumns", "phys")));
		AclRelation storedView = new AclRelation(null, catalog, row("catalog", "sales", "name", "big", "form", "view",
		                                                            "view_sql", "SELECT 1"));
		storedView.setViewSql("SELECT 2");
		assertEquals(List.of("ALTER VIRTUAL VIEW sales.big SET AS SELECT 2"), storedView.alterStatements(null, Set.of("viewSql")));
		assertEquals(List.of("DROP VIRTUAL VIEW sales.big"), storedView.dropStatements());
	}

	@Test
	public void schemasFunctionsAndReferences() throws Exception {
		AclVirtualCatalog catalog = new AclVirtualCatalog(null, null, row("catalog", "c"));
		AclVirtualSchema alias = new AclVirtualSchema(null, catalog, Map.of());
		alias.setName("raw.eu");
		alias.setPhysPath("memory.raw_eu");
		alias.setComment("eu");
		assertEquals(List.of("CREATE VIRTUAL SCHEMA c.raw.eu AS memory.raw_eu COMMENT 'eu'"), alias.createStatements());
		alias.setKind("expansion");
		assertEquals(List.of("CREATE VIRTUAL SCHEMA c.raw.eu FROM memory.raw_eu COMMENT 'eu'"), alias.createStatements());
		AclVirtualSchema stored = new AclVirtualSchema(null, catalog, row("catalog", "c", "path", "raw", "phys_path", "memory.s2"));
		assertEquals("alias", stored.getKind());
		stored.setPhysPath("memory.s3");
		stored.setComment("y");
		assertEquals(List.of("ALTER VIRTUAL SCHEMA c.raw SET PHYS memory.s3", "COMMENT ON VIRTUAL SCHEMA c.raw IS 'y'"),
		             stored.alterStatements(null, Set.of("physPath", "comment")));
		assertEquals(List.of("DROP VIRTUAL SCHEMA c.raw"), stored.dropStatements());
		AclVirtualSchema expansion = new AclVirtualSchema(null, catalog, row("catalog", "c", "path", "cur", "origin", "memory.s2"));
		assertEquals("expansion", expansion.getKind());
		assertEquals("ALTER VIRTUAL SCHEMA c.cur REFRESH PRUNE", expansion.refreshStatement(true));

		AclFunctionEntry macro = new AclFunctionEntry(null, catalog, Map.of());
		macro.setName("perday");
		macro.setParams("m INTEGER");
		macro.setReturns("id INTEGER NOT NULL, amount INTEGER");
		macro.setPrimaryKey("id");
		macro.setTemplate("SELECT id, amount FROM memory.main.orders WHERE amount >= acl_arg(1)");
		assertEquals(List.of("CREATE VIRTUAL TABLE FUNCTION c.perday(m INTEGER) RETURNS TABLE (id INTEGER NOT NULL, amount "
		                     + "INTEGER) PRIMARY KEY (id) AS SELECT id, amount FROM memory.main.orders WHERE amount >= acl_arg(1)"),
		             macro.createStatements());
		AclFunctionEntry scalar = new AclFunctionEntry(null, catalog, Map.of());
		scalar.setName("shout");
		scalar.setKind("scalar");
		scalar.setParams("text VARCHAR");
		scalar.setReturns("VARCHAR");
		scalar.setTemplate("upper(acl_arg(1))");
		assertEquals(List.of("CREATE VIRTUAL SCALAR c.shout(text VARCHAR) RETURNS VARCHAR AS upper(acl_arg(1))"),
		             scalar.createStatements());
		AclFunctionEntry alias2 = new AclFunctionEntry(null, catalog, Map.of());
		alias2.setName("rng");
		alias2.setForm("alias");
		alias2.setTarget("range");
		assertEquals(List.of("CREATE VIRTUAL TABLE FUNCTION c.rng ALIAS OF range"), alias2.createStatements());
		AclFunctionEntry storedFn = new AclFunctionEntry(null, catalog, row("catalog", "c", "name", "sh", "kind", "scalar",
		                                                                   "form", "macro", "template", "upper(acl_arg(1))"));
		storedFn.setTemplate("lower(acl_arg(1))");
		storedFn.setComment("low");
		assertEquals(List.of("ALTER VIRTUAL SCALAR c.sh SET MACRO lower(acl_arg(1))", "COMMENT ON VIRTUAL SCALAR c.sh IS 'low'"),
		             storedFn.alterStatements(null, Set.of("template", "comment")));
		assertEquals(List.of("DROP VIRTUAL SCALAR c.sh"), storedFn.dropStatements());

		AclReferenceEntry reference = new AclReferenceEntry(null, catalog, Map.of());
		reference.setName("orders_customer");
		reference.setFromObject("orders");
		reference.setToObject("customers");
		reference.setPairs("customer_id = id");
		reference.setCardinality("many_to_one");
		reference.setComment("the customer");
		assertEquals(List.of("CREATE VIRTUAL REFERENCE c.orders_customer FROM orders TO customers ON (customer_id = id) "
		                     + "CARDINALITY many_to_one COMMENT 'the customer'"), reference.createStatements());
		AclReferenceEntry toFunction = new AclReferenceEntry(null, catalog, Map.of());
		toFunction.setName("cust_orders");
		toFunction.setFromObject("customers");
		toFunction.setToObject("orders_of");
		toFunction.setToKind("function");
		toFunction.setArguments("cust => id");
		toFunction.setOptional(true);
		assertEquals(List.of("CREATE VIRTUAL REFERENCE c.cust_orders FROM customers TO FUNCTION orders_of(cust => id) OPTIONAL"),
		             toFunction.createStatements());
		AclReferenceEntry storedRef = new AclReferenceEntry(null, catalog, row("catalog", "c", "name", "ab", "optional", false,
		                                                                       "cardinality", "many_to_one"));
		storedRef.setOptional(true);
		storedRef.setCardinality("one_to_one");
		assertEquals(List.of("ALTER VIRTUAL REFERENCE c.ab SET CARDINALITY one_to_one", "ALTER VIRTUAL REFERENCE c.ab SET OPTIONAL true"),
		             storedRef.alterStatements(null, Set.of("optional", "cardinality")));
		assertEquals(List.of("DROP VIRTUAL REFERENCE c.ab"), storedRef.dropStatements());
	}

	@Test
	public void identity() throws Exception {
		AclIssuer issuer = new AclIssuer(null, null, Map.of());
		issuer.setName("kc");
		issuer.setUrl("https://kc/realms/x");
		issuer.setSecret("kc_keys");
		issuer.setSecretService("corp");
		assertEquals(List.of("CREATE ISSUER kc URL 'https://kc/realms/x' FROM SECRET kc_keys IN corp"), issuer.createStatements());
		// a quoted name with no URL would be the short form's URL - `URL ''` keeps it a name (the URL is the secret's)
		AclIssuer keyword = new AclIssuer(null, null, Map.of());
		keyword.setName("admin");
		keyword.setSecret("kc_keys");
		assertEquals(List.of("CREATE ISSUER \"admin\" URL '' FROM SECRET kc_keys"), keyword.createStatements());
		AclIssuer stored = new AclIssuer(null, null, row("name", "kc", "url", "https://a", "secret", "s"));
		stored.setUrl("https://b");
		stored.setSecret("");
		assertEquals(List.of("ALTER ISSUER kc SET URL 'https://b'", "ALTER ISSUER kc DROP FROM SECRET"),
		             stored.alterStatements(null, Set.of("url", "secret")));
		// from a URL to a secret carrying it: one statement (either half alone is refused by the node)
		AclIssuer moving = new AclIssuer(null, null, row("name", "kc", "url", "https://a"));
		moving.setUrl("");
		moving.setSecret("kc_keys");
		assertEquals(List.of("ALTER ISSUER kc SET URL '' FROM SECRET kc_keys"), moving.alterStatements(null, Set.of("url", "secret")));

		AclClient client = new AclClient(null, stored, Map.of());
		client.setName("desktop");
		client.setAudiences("'account'");
		client.setRequires("tier = 'gold', 'x' IN groups");
		client.setRolesFrom("'realm_access.roles'");
		client.setUnmapped("as_role");
		client.setClientId("acl-desktop");
		client.setFlows("authcode, device");
		assertEquals(List.of("CREATE CLIENT desktop ISSUER kc AUDIENCES ('account') REQUIRE (tier = 'gold', 'x' IN groups) "
		                     + "ROLES FROM ('realm_access.roles') UNMAPPED AS ROLE CLIENT ID 'acl-desktop' FLOWS (authcode, device)"),
		             client.createStatements());
		Map<String, Object> requires = new java.util.LinkedHashMap<>();
		requires.put("path", "region");
		requires.put("op", "in");
		requires.put("values", List.of("eu", "us"));
		Map<String, Object> constant = new java.util.LinkedHashMap<>();
		constant.put("name", "fixed");
		constant.put("paths", List.of());
		constant.put("constant", "v");
		AclClient storedClient = new AclClient(null, stored, row("name", "desktop", "issuer", "kc", "azp", List.of("a"),
		                                                         "requires", List.of(requires), "attributes", List.of(constant),
		                                                         "implicit", false));
		assertEquals("region IN ('eu', 'us')", storedClient.getRequires());
		assertEquals("fixed = CONSTANT 'v'", storedClient.getAttributes());
		// a stored path or name a word cannot hold is written back double-quoted, as the node reads it (duckdb-acl 4c)
		assertEquals("\"custom:tenant\" = 'x'", AclClient.requires(List.of(Map.of("path", "custom:tenant", "op", "eq",
		                                                                             "values", List.of("x")))));
		assertEquals("'admin' IN \"cognito:groups\"", AclClient.requires(List.of(Map.of("path", "cognito:groups",
		                                                                                 "op", "contains", "values",
		                                                                                 List.of("admin")))));
		assertEquals("realm_access.roles = 'x'", AclClient.requires(List.of(Map.of("path", "realm_access.roles", "op",
		                                                                          "eq", "values", List.of("x")))));
		assertEquals("\"tenant id\" = 'tid'", AclClient.attributes(List.of(Map.of("name", "tenant id", "paths",
		                                                                          List.of("tid")))));
		storedClient.setAzp("");
		storedClient.setTokenType("");
		assertEquals(List.of("ALTER CLIENT desktop SET AZP ()", "ALTER CLIENT desktop SET TOKEN TYPE ''"),
		             storedClient.alterStatements(null, Set.of("azp", "tokenType")));
		AclClient implicit = new AclClient(null, stored, row("name", "kc", "issuer", "kc", "implicit", true));
		implicit.setRolesFrom("'roles'");
		assertEquals("the implicit client changes through its issuer", List.of("ALTER ISSUER kc SET ROLES FROM ('roles')"),
		             implicit.alterStatements(null, Set.of("rolesFrom")));

		AclRoleMapping mapping = new AclRoleMapping(null, null, Map.of());
		mapping.setExternalValue("steward");
		mapping.setScopeName("desktop");
		mapping.setRole("steward");
		assertEquals(List.of("MAP CLAIM 'steward' FROM CLIENT desktop TO ROLE steward"), mapping.createStatements());
		mapping.setSource("group");
		mapping.setScopeKind("issuer");
		assertEquals(List.of("DROP MAP GROUP 'steward' FROM ISSUER desktop TO ROLE steward"), mapping.dropStatements());
	}

	/** Spec 016: the scripts of a role, a group and a grant - set (FAIL unwritten), CONTINUE, dropped when emptied. */
	@Test
	public void scripts() throws Exception {
		AclRole role = new AclRole(null, null, row("role", "Mixed Case", "session_script", "SET a = 1",
		                                           "session_on_error", "fail"));
		role.setSessionScript("SET TimeZone = 'UTC'");
		assertEquals(List.of("ALTER ROLE \"Mixed Case\" SET SESSION SCRIPT 'SET TimeZone = ''UTC'''"),
		             role.alterStatements(null, Set.of(AclScriptedObject.SESSION_SCRIPT)));
		role.setSessionOnError("continue");
		assertEquals(List.of("ALTER ROLE \"Mixed Case\" SET SESSION SCRIPT 'SET TimeZone = ''UTC''' ON ERROR CONTINUE"),
		             role.alterStatements(null, Set.of(AclScriptedObject.SESSION_ON_ERROR)));
		role.setSessionScript("  ");
		assertEquals(List.of("ALTER ROLE \"Mixed Case\" DROP SESSION SCRIPT"),
		             role.alterStatements(null, Set.of(AclScriptedObject.SESSION_SCRIPT)));
		// a user context script: emptied where none is stored writes nothing
		role.setCallScript("SET VARIABLE x = 1");
		assertEquals(List.of("ALTER ROLE \"Mixed Case\" SET USER CONTEXT SCRIPT 'SET VARIABLE x = 1'"),
		             role.alterStatements(null, Set.of(AclScriptedObject.CALL_SCRIPT)));
		role.setCallScript("");
		assertEquals(List.of(), role.alterStatements(null, Set.of(AclScriptedObject.CALL_SCRIPT)));
		assertEquals("SET a = 1", role.stored(null, AclScriptedObject.SESSION_SCRIPT));

		AclResourceGroup group = new AclResourceGroup(null, null, row("group", "north", "call_script", "SET x = 1",
		                                                              "call_on_error", "continue"));
		assertEquals("continue", group.getCallOnError());
		group.setCallScript(null);
		assertEquals(List.of("ALTER RESOURCE GROUP north DROP USER CONTEXT SCRIPT"),
		             group.alterStatements(null, Set.of(AclScriptedObject.CALL_SCRIPT)));
		AclResourceGroup made = new AclResourceGroup(null, null, Map.of());
		made.markCreating();
		made.setName("g");
		made.setSessionScript("SET a = 1");
		made.setSessionOnError("continue");
		assertEquals(List.of("CREATE RESOURCE GROUP g ()", "ALTER RESOURCE GROUP g SET SESSION SCRIPT 'SET a = 1' ON "
		                     + "ERROR CONTINUE"), made.createStatements());

		AclRoleGroup grant = new AclRoleGroup(null, null, row("group", "north", "role", "analyst"));
		grant.setSessionScript("SET VARIABLE region = 'n'");
		grant.setCallScript("SET VARIABLE c = 1");
		grant.setCallOnError("continue");
		assertEquals(List.of("ALTER RESOURCE GROUP north FOR ROLE analyst SET SESSION SCRIPT 'SET VARIABLE region = ''n'''",
		                     "ALTER RESOURCE GROUP north FOR ROLE analyst SET USER CONTEXT SCRIPT 'SET VARIABLE c = 1' ON "
		                     + "ERROR CONTINUE"),
		             grant.alterStatements(null, Set.of(AclScriptedObject.SESSION_SCRIPT, AclScriptedObject.CALL_ON_ERROR)));
		assertEquals("SELECT * FROM platform.\"role_resource_groups\" WHERE \"group\" = 'north' AND \"role\" = 'analyst'",
		             grant.selfSql());

		// Try: a role's, a grant's, a group's (the session's role named)
		assertEquals("SELECT * FROM platform.\"try_session_script\"('', 'Mixed Case', 'SELECT 1', 'fail')",
		             role.trySql("SELECT 1", "fail", ""));
		assertEquals("SELECT * FROM platform.\"try_session_script\"('north', 'analyst', 'it''s', 'continue', 'analyst', "
		             + "'north')",
		             grant.trySql("it's", "continue", null));
		assertEquals("SELECT * FROM platform.\"try_session_script\"('north', '', 'SELECT 1', 'fail', 'analyst', 'north')",
		             group.trySql("SELECT 1", "fail", "analyst"));
		assertThrows(DBException.class, () -> group.trySql("SELECT 1", "fail", " "));
		assertEquals("2 role analyst (edited): ok", AclScriptedObject.trialLine(
		    row("pos", 2, "level", "role", "role", "analyst", "edited", true, "ok", true)));
		assertEquals("3 grant: Catalog error at 2:1 - no such table", AclScriptedObject.trialLine(
		    row("pos", 3, "level", "grant", "ok", false, "error_class", "Catalog", "line", 2, "column", 1, "message",
		        "no such table")));
		assertEquals("session: refused by the group script", AclScriptedObject.trialLine(
		    row("level", "session", "ok", false, "message", "refused by the group script")));
		assertEquals("session: served", AclScriptedObject.trialLine(row("level", "session", "ok", true)));
	}

	/** Spec 016: a source's cache reset levels - own set (also ''), back to the default; its refresh. */
	@Test
	public void sourceCacheResets() throws Exception {
		List<Map<String, Object>> rows = List.of(
		    row("database", "Phys", "type", "postgres", "attached", true, "level", "TABLE", "sql", "CALL t()", "origin", "set"),
		    row("database", "Phys", "type", "postgres", "attached", true, "level", "SCHEMA", "sql", "SELECT 1", "origin",
		        "default"),
		    row("database", "Phys", "type", "postgres", "attached", true, "level", "SOURCE", "sql", "", "origin", "set"),
		    row("database", "elsewhere", "type", null, "attached", false, "level", "TABLE", "sql", "", "origin", "default"));
		List<Map<String, Object>> sources = AclSource.byDatabase(rows);
		assertEquals(2, sources.size());
		AclSource phys = new AclSource(null, null, sources.get(0));
		assertTrue(phys.hasLevels());
		assertTrue(phys.isAttached());
		assertEquals("postgres", phys.getType());
		assertTrue(phys.isOwn("TABLE"));
		assertFalse(phys.isOwn("SCHEMA"));
		assertEquals("SELECT 1", phys.getReset("SCHEMA"));
		assertFalse(new AclSource(null, null, sources.get(1)).isAttached());

		phys.setSchemaOwn(true);
		phys.setSchemaReset("CALL s(${schema})");
		phys.setTableOwn(false);
		phys.setSourceReset("");
		assertEquals(List.of("ALTER SOURCE Phys DROP CACHE RESET TABLE",
		                     "ALTER SOURCE Phys SET CACHE RESET SCHEMA 'CALL s(${schema})'",
		                     "ALTER SOURCE Phys SET CACHE RESET SOURCE ''"),
		             phys.alterStatements(null, Set.of("tableOwn", "schemaOwn", "schemaReset", "sourceReset")));
		// unticking a level that was the default writes nothing
		AclSource again = new AclSource(null, null, sources.get(0));
		again.setSchemaOwn(false);
		assertEquals(List.of(), again.alterStatements(null, Set.of("schemaOwn")));
		assertEquals("true", again.stored(null, "tableOwn"));
		assertEquals("SELECT 1", again.stored(null, "schemaReset"));

		assertEquals(List.of("REFRESH SOURCE Phys", "REFRESH SOURCE Phys.<schema>", "REFRESH SOURCE Phys.<schema>.<table>"),
		             phys.operation(AclSource.REFRESH));
		assertEquals("refresh_source", phys.operationFunction(AclSource.REFRESH));
		assertFalse(phys.operationChangesTree(AclSource.REFRESH));
		assertEquals(List.of(), new AclSource(null, null, sources.get(1)).operation(AclSource.REFRESH));
		// a source the attached listing gave, on a node without the view: attached, its levels unread, not editable
		AclSource listed = new AclSource(null, null, row("source", "my db"));
		assertTrue(listed.isAttached());
		assertFalse(listed.hasLevels());
		assertFalse(listed.isEditable());
		assertEquals(List.of("REFRESH SOURCE \"my db\"", "REFRESH SOURCE \"my db\".<schema>",
		                     "REFRESH SOURCE \"my db\".<schema>.<table>"), listed.operation(AclSource.REFRESH));
	}

	@Test
	public void functionsGroupsAndAdministration() throws Exception {
		AclFunctionCategory category = new AclFunctionCategory(null, null, Map.of());
		category.setName("mine");
		category.setComment("m");
		assertEquals(List.of("CREATE FUNCTION CATEGORY mine COMMENT 'm'"), category.createStatements());
		AclFunctionCategory storedCategory = new AclFunctionCategory(null, null, row("category", "mine"));
		AclCategoryMember member = new AclCategoryMember(null, storedCategory, Map.of());
		member.setFunction("range TABLE");
		assertEquals(List.of("ALTER FUNCTION CATEGORY mine ADD (range TABLE)"), member.createStatements());
		AclCategoryMember storedMember = new AclCategoryMember(null, storedCategory, row("database", "system", "schema",
		                                                                                 "main", "name", "upper", "kind", "scalar"));
		assertEquals(List.of("ALTER FUNCTION CATEGORY mine DROP (system.main.upper)"), storedMember.dropStatements());

		AclFunctionGrant grant = new AclFunctionGrant(null, null, Map.of());
		grant.setCategory("mine");
		grant.setRole("analyst");
		assertEquals(List.of("GRANT FUNCTION CATEGORY mine TO ROLE analyst"), grant.createStatements());
		grant.setAllowed(false);
		assertEquals(List.of("DENY FUNCTION CATEGORY mine TO ROLE analyst"), grant.createStatements());
		AclFunctionGrant everyone = new AclFunctionGrant(null, null, row("role", "", "database", "system", "schema", "main",
		                                                                 "name", "lower", "kind", "scalar", "allowed", true));
		assertEquals(List.of("REVOKE FUNCTION system.main.lower FROM ALL ROLES"), everyone.dropStatements());

		AclResourceGroup group = new AclResourceGroup(null, null, Map.of());
		group.setName("g");
		group.setWindowStart("8");
		group.setBatchBytes("32MiB");
		group.setDefault(true);
		assertEquals(List.of("CREATE RESOURCE GROUP g (window_start 8, batch_bytes '32MiB') DEFAULT"), group.createStatements());
		AclResourceGroup storedGroup = new AclResourceGroup(null, null, row("group", "g", "max_sessions", 5L, "is_default", true));
		storedGroup.setMaxSessions("7");
		storedGroup.setDefault(false);
		assertEquals(List.of("ALTER RESOURCE GROUP g SET (max_sessions 7)", "ALTER RESOURCE GROUP g DROP DEFAULT"),
		             storedGroup.alterStatements(null, Set.of("maxSessions", "default")));
		storedGroup.setMaxSessions("");
		try {
			storedGroup.alterStatements(null, Set.of("maxSessions"));
			org.junit.Assert.fail("a limit is never unset");
		} catch (org.jkiss.dbeaver.DBException expected) {
			assertTrue(expected.getMessage().contains("never unset"));
		}

		AclRole role = new AclRole(null, null, row("role", "auditor"));
		AclRoleGroup bound = new AclRoleGroup(null, role, Map.of());
		bound.setName("g");
		assertEquals(List.of("GRANT RESOURCE GROUP g TO ROLE auditor"), bound.createStatements());
		AclAdminScope scope = new AclAdminScope(null, role, Map.of());
		scope.setName("observe");
		assertEquals(List.of("GRANT ADMIN observe TO ROLE auditor"), scope.createStatements());
		assertEquals(List.of("REVOKE ADMIN observe FROM ROLE auditor"), scope.dropStatements());
		// a scope is a word to the node, never a quoted name - `policy` and `cluster` are duckdb keywords
		scope.setName("policy");
		assertEquals(List.of("GRANT ADMIN policy TO ROLE auditor"), scope.createStatements());
		assertEquals(List.of("REVOKE ADMIN policy FROM ROLE auditor"), scope.dropStatements());
		AclPlatformGrant view = new AclPlatformGrant(null, role, Map.of());
		view.setObject("sessions");
		assertEquals(List.of("GRANT VIEW platform.sessions TO ROLE auditor"), view.createStatements());
		view.setKind("function");
		view.setObject("kill_session");
		view.setAllowed(false);
		assertEquals(List.of("DENY FUNCTION platform.kill_session TO ROLE auditor"), view.createStatements());
		AclPlatformGrant source = new AclPlatformGrant(null, role, row("role", "auditor", "kind", "source", "object", "memory.main"));
		assertEquals(List.of("REVOKE SOURCE memory.main FROM ROLE auditor"), source.dropStatements());
	}

	@Test
	public void nodeAndCluster() throws Exception {
		AclSession session = new AclSession(null, null, row("id", "62F31C2A7615", "subject", "analyst1"));
		assertEquals(List.of("KILL SESSION '62F31C2A7615'"), session.operation("kill"));
		assertEquals("SET SESSION '62F31C2A7615' AUDIT LEVEL ALL", session.operation("audit").get(0));
		assertEquals("SET SESSION '62F31C2A7615' AUDIT LEVEL DEFAULT", session.operation("audit").get(4));
		assertEquals("PROFILE SESSION '62F31C2A7615' SAMPLED", session.operation("profile").get(1));
		AclNodeLoad node = new AclNodeLoad(null, null, row("draining", false));
		assertEquals(List.of("DRAIN NODE"), node.operation("drain"));
		assertEquals(List.of("RESUME NODE"), node.operation("resume"));

		AclDriftEntry setting = new AclDriftEntry(null, null, row("kind", "setting", "name", "threads", "state", "differs",
		                                                          "node_value", "16"));
		assertEquals(List.of("CLUSTER SET threads = 16"), setting.operation("into_profile"));
		AclDriftEntry database = new AclDriftEntry(null, null, row("kind", "database", "name", "pg", "state", "node_only",
		                                                           "node_value", "host=db dbname=x"));
		assertEquals("CLUSTER ATTACH 'host=db dbname=x' AS pg (TYPE <type>, SECRET <secret>)", database.operation("into_profile").get(0));
		assertTrue(RepairStatements.hasPlaces(database.operation("into_profile").get(0)));
		AclDriftEntry same = new AclDriftEntry(null, null, row("kind", "setting", "name", "x", "state", "same"));
		assertEquals("nothing to add", List.of(), same.operation("into_profile"));

		AclClusterItem threads = new AclClusterItem(null, null, Map.of());
		threads.setName("threads");
		threads.setValue("4");
		assertEquals(List.of("CLUSTER SET threads = 4"), threads.createStatements());
		threads.setScope("g1");
		threads.setValue("2GB");
		assertEquals(List.of("CLUSTER SET threads = '2GB' IN GROUP g1"), threads.createStatements());
		assertEquals(List.of("CLUSTER RESET threads IN GROUP g1"), threads.dropStatements());
		// a setting's name is a word too (`schema`, `user` are keywords; `TimeZone` keeps its capitals)
		AclClusterItem schema = new AclClusterItem(null, null, Map.of());
		schema.setName("schema");
		schema.setValue("main");
		assertEquals(List.of("CLUSTER SET schema = 'main'"), schema.createStatements());
		assertEquals(List.of("CLUSTER RESET schema"), schema.dropStatements());
		AclClusterItem source = new AclClusterItem(null, null, Map.of());
		source.setKind("source");
		source.setName("pg");
		source.setPath("host=db dbname=x");
		source.setType("postgres");
		source.setSecret("pg_secret");
		source.setLineage("postgres://db:5432/x");
		assertEquals(List.of("CLUSTER ATTACH 'host=db dbname=x' AS pg (TYPE postgres, SECRET pg_secret) LINEAGE "
		                     + "'postgres://db:5432/x'"), source.createStatements());
		assertEquals(List.of("CLUSTER DETACH pg"), source.dropStatements());
		AclClusterItem extension = new AclClusterItem(null, null, row("kind", "extension", "name", "spatial",
		                                                              "spec", Map.of("version", "1.2", "repository", "hugr")));
		extension.setVersion("1.3");
		assertEquals(List.of("CLUSTER UPDATE EXTENSION spatial VERSION '1.3'"), extension.alterStatements(null, Set.of("version")));
		assertEquals(List.of("CLUSTER REMOVE EXTENSION spatial"), extension.dropStatements());
		assertEquals("READ_ONLY, SCHEMA 'x'", AclClusterItem.options("{\"READ_ONLY\": true, \"SCHEMA\": \"x\"}"));
	}
}
