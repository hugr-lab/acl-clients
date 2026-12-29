package io.github.hugrlab.acl.dbeaver.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.swtbot.eclipse.finder.SWTWorkbenchBot;
import org.eclipse.swtbot.swt.finder.junit.SWTBotJunit4ClassRunner;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotShell;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.ext.acl.model.access.AclAdminScope;
import org.jkiss.dbeaver.ext.acl.model.access.AclCatalogGrant;
import org.jkiss.dbeaver.ext.acl.model.access.AclCategoryMember;
import org.jkiss.dbeaver.ext.acl.model.access.AclClient;
import org.jkiss.dbeaver.ext.acl.model.access.AclFunctionCategory;
import org.jkiss.dbeaver.ext.acl.model.access.AclFunctionGrant;
import org.jkiss.dbeaver.ext.acl.model.access.AclIssuer;
import org.jkiss.dbeaver.ext.acl.model.access.AclResourceGroup;
import org.jkiss.dbeaver.ext.acl.model.access.AclRoleGroup;
import org.jkiss.dbeaver.ext.acl.model.access.AclRoleMapping;
import org.jkiss.dbeaver.ext.acl.model.access.AclFinding;
import org.jkiss.dbeaver.ext.acl.model.access.AclFunctionEntry;
import org.jkiss.dbeaver.ext.acl.model.access.AclReferenceEntry;
import org.jkiss.dbeaver.ext.acl.model.access.AclVirtualSchema;
import org.jkiss.dbeaver.ext.acl.model.access.AclObjectGrant;
import org.jkiss.dbeaver.ext.acl.model.access.AclPlatformObject;
import org.jkiss.dbeaver.ext.acl.model.access.AclObjectSchema;
import org.jkiss.dbeaver.ext.acl.model.access.AclRelation;
import org.jkiss.dbeaver.ext.acl.model.access.AclRole;
import org.jkiss.dbeaver.ext.acl.model.access.AclScriptedObject;
import org.jkiss.dbeaver.ext.acl.model.access.AclSource;
import org.jkiss.dbeaver.ext.acl.model.access.AclVirtualCatalog;
import org.jkiss.dbeaver.ext.acl.model.access.PlatformSql;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.edit.DBECommand;
import org.jkiss.dbeaver.model.edit.DBECommandContext;
import org.jkiss.dbeaver.model.edit.DBEObjectMaker;
import org.jkiss.dbeaver.model.edit.DBEPersistAction;
import org.jkiss.dbeaver.model.exec.DBCExecutionContext;
import org.jkiss.dbeaver.model.exec.DBCExecutionPurpose;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCSession;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCStatement;
import org.jkiss.dbeaver.model.impl.edit.AbstractCommandContext;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSObject;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.jkiss.dbeaver.runtime.properties.PropertySourceEditable;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The editors (spec 008.1) in a running DBeaver against dev/node.sh, through DBeaver's own command path - the object
 * managers, a property edit as the properties panel makes it (PropertySourceEditable), the script a save previews,
 * saveChanges - as steward1 (the policy bundle), curator1 (manage on the catalog scratch only) and analyst1 (none).
 */
@RunWith(SWTBotJunit4ClassRunner.class)
public class LiveEditTest {
	private static final VoidProgressMonitor MONITOR = new VoidProgressMonitor();
	private static final String ROLE = "t008 Role";
	private static final String CATALOG = "t008cat";
	private static final String GRANTEE = "t008 Grantee";
	private static DBPDataSourceContainer steward;
	private static DBPDataSourceContainer curator;

	static synchronized AclDataSource steward() throws Exception {
		if (steward == null) {
			Workbench.waitUp();
			steward = LiveTreeTest.connect("steward1", "steward1-pass");
		}
		return (AclDataSource) steward.getDataSource();
	}

	static synchronized AclDataSource curator() throws Exception {
		if (curator == null) {
			Workbench.waitUp();
			curator = LiveTreeTest.connect("curator1", "curator1-pass");
		}
		return (AclDataSource) curator.getDataSource();
	}

	/** An explicit client is dropped before its issuer (the node refuses the issuer while one names it). */
	private static void identityCleanUp(AclDataSource acl) throws Exception {
		run(acl, "DROP CLIENT IF EXISTS t008_client");
		run(acl, "DROP ISSUER IF EXISTS t008_issuer");
		run(acl, "DROP FUNCTION CATEGORY IF EXISTS t008_cat");
		run(acl, "DROP RESOURCE GROUP IF EXISTS t008_group");
		run(acl, "DROP ROLE IF EXISTS t008_mapped");
	}

	@AfterClass
	public static void cleanUp() throws Exception {
		if (steward != null) {
			run(steward(), "DROP VIRTUAL CATALOG IF EXISTS " + CATALOG + " CASCADE");
			run(steward(), "DROP ROLE IF EXISTS \"" + ROLE + "\"");
			run(steward(), "DROP ROLE IF EXISTS \"" + GRANTEE + "\"");
			run(steward(), "DROP ROLE IF EXISTS t008_txn");
			run(steward(), "DROP VIRTUAL CATALOG IF EXISTS t008b CASCADE");
			identityCleanUp(steward());
		}
	}

	private static DBECommandContext context(AclDataSource acl) {
		DBCExecutionContext execution = DBUtils.getDefaultContext(acl, true);
		return new AbstractCommandContext(execution, false) {
		};
	}

	@SuppressWarnings("unchecked")
	private static <T extends AclPlatformObject> T create(DBECommandContext context, Class<T> type, DBSObject container)
	    throws DBException {
		DBEObjectMaker<T, DBSObject> maker = DBWorkbench.getPlatform().getEditorsRegistry().getObjectManager(type,
		                                                                                                 DBEObjectMaker.class);
		assertNotNull("a manager for " + type.getSimpleName(), maker);
		assertTrue("Create is offered", maker.canCreateObject(container));
		return maker.createNewObject(MONITOR, context, container, null, new HashMap<>());
	}

	@SuppressWarnings("unchecked")
	private static <T extends AclPlatformObject> void delete(DBECommandContext context, T object) throws DBException {
		DBEObjectMaker<T, DBSObject> maker = DBWorkbench.getPlatform().getEditorsRegistry()
		    .getObjectManager(object.getClass(), DBEObjectMaker.class);
		assertTrue("Delete is offered", maker.canDeleteObject(object));
		maker.deleteObject(context, object, new HashMap<>());
	}

	/** A property edit as the properties panel makes it: through the object's editor, into the command context. */
	private static void set(DBECommandContext context, Object object, String id, Object value) {
		PropertySourceEditable source = new PropertySourceEditable(context, object, object);
		source.collectProperties();
		assertTrue("property " + id + " is editable", source.isEditable(object));
		// by its descriptor: a grant's RLS and columns are hidden from the panel (their tabs edit them)
		source.setPropertyValue(MONITOR, object, org.jkiss.dbeaver.ext.acl.ui.grant.PolicyPage.descriptor(source, object, id), value);
	}

	/** What Save previews: every command's statements, in order. */
	private static List<String> script(DBECommandContext context) throws DBException {
		List<String> out = new ArrayList<>();
		for (DBECommand<?> command : context.getFinalCommands()) {
			command.validateCommand(MONITOR, new HashMap<>());
			DBEPersistAction[] actions = command.getPersistActions(MONITOR, context.getExecutionContext(), new HashMap<>());
			if (actions != null) {
				for (DBEPersistAction action : actions) {
					out.add(action.getScript());
				}
			}
		}
		return out;
	}

	private static List<Map<String, Object>> rows(AclDataSource acl, String sql) throws DBException {
		return acl.platformRows(MONITOR, sql);
	}

	private static void run(AclDataSource acl, String sql) throws Exception {
		try (JDBCSession session = DBUtils.openUtilSession(MONITOR, acl, "t008");
		     JDBCStatement statement = session.createStatement()) {
			statement.execute(sql);
		}
	}

	private static <T extends AclPlatformObject> T find(List<T> list, String name) {
		for (T each : list) {
			if (name.equals(each.getName())) {
				return each;
			}
		}
		return null;
	}

	@Test
	public void aRoleFromCreateToDrop() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		DBECommandContext context = context(acl);
		AclRole role = create(context, AclRole.class, acl);
		set(context, role, "name", ROLE);
		set(context, role, "comment", "made by a test");
		set(context, role, "defaultClaims", "tenant = 'acme'");
		assertEquals(List.of("CREATE ROLE \"t008 Role\" CLAIMS (tenant = 'acme')",
		                     "ALTER ROLE \"t008 Role\" SET COMMENT 'made by a test'"), script(context));
		context.saveChanges(MONITOR, new HashMap<>());
		assertEquals("made by a test", rows(acl, PlatformSql.view("roles", "role", ROLE)).get(0).get("comment"));
		assertEquals("acme", rows(acl, PlatformSql.view("role_claims", "role", ROLE)).get(0).get("value"));

		// read again: what the node holds; an edit of one property is one statement
		role.setPersisted(true);
		role.refreshObject(MONITOR);
		assertEquals("tenant = 'acme'", role.getDefaultClaims(MONITOR));
		DBECommandContext edit = context(acl);
		set(edit, role, "comment", "changed");
		assertEquals(List.of("ALTER ROLE \"t008 Role\" SET COMMENT 'changed'"), script(edit));
		edit.saveChanges(MONITOR, new HashMap<>());
		assertEquals("changed", rows(acl, PlatformSql.view("roles", "role", ROLE)).get(0).get("comment"));

		// changed on the node behind the form: asked first - "No" saves nothing
		role.refreshObject(MONITOR);
		run(acl, "ALTER ROLE \"t008 Role\" SET COMMENT 'meanwhile'");
		DBECommandContext stale = context(acl);
		set(stale, role, "comment", "mine");
		AtomicReference<Throwable> saved = new AtomicReference<>();
		Thread save = new Thread(() -> {
			try {
				stale.saveChanges(MONITOR, new HashMap<>());
			} catch (Throwable t) {
				saved.set(t);
			}
		});
		save.start();
		SWTBotShell asked = new SWTWorkbenchBot().shell("Changed on the node");
		String text = LiveConsoleTest.textsOf(asked);
		assertTrue(text, text.contains("comment: was 'changed', now 'meanwhile'"));
		asked.bot().button("No").click();
		save.join(30_000);
		assertNotNull("not saved", saved.get());
		assertTrue(saved.get().getMessage(), saved.get().getMessage().contains("was changed on the node meanwhile"));
		assertEquals("meanwhile", rows(acl, PlatformSql.view("roles", "role", ROLE)).get(0).get("comment"));

		DBECommandContext drop = context(acl);
		delete(drop, role);
		assertEquals(List.of("DROP ROLE \"t008 Role\""), script(drop));
		drop.saveChanges(MONITOR, new HashMap<>());
		assertTrue(rows(acl, PlatformSql.view("roles", "role", ROLE)).isEmpty());
	}

	@Test
	public void aCatalogItsTableAndTheGrants() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		run(acl, "CREATE ROLE IF NOT EXISTS \"" + GRANTEE + "\"");
		DBECommandContext context = context(acl);
		AclVirtualCatalog catalog = create(context, AclVirtualCatalog.class, acl);
		set(context, catalog, "name", CATALOG);
		set(context, catalog, "comment", "a test's");
		context.saveChanges(MONITOR, new HashMap<>());
		catalog.setPersisted(true);
		assertEquals("a test's", rows(acl, PlatformSql.view("catalogs", "catalog", CATALOG)).get(0).get("comment"));

		DBECommandContext table = context(acl);
		AclRelation orders = create(table, AclRelation.class, catalog);
		set(table, orders, "name", "Order Items");
		set(table, orders, "phys", "memory.main.orders");
		set(table, orders, "declaredColumns", "id, amount, tenant");
		set(table, orders, "rls", "amount > 0");
		set(table, orders, "primaryKey", "id");
		assertEquals(List.of("CREATE VIRTUAL TABLE t008cat.\"Order Items\" AS memory.main.orders COLUMNS (id, "
		                     + "amount, tenant) RLS (amount > 0) PRIMARY KEY (id)"), script(table));
		table.saveChanges(MONITOR, new HashMap<>());
		orders.setPersisted(true);
		orders.refreshObject(MONITOR);
		assertEquals("id, amount, tenant", orders.getDeclaredColumns(MONITOR));
		assertEquals("id", orders.getPrimaryKey(MONITOR));
		assertEquals("amount > 0", orders.getRls());

		DBECommandContext narrow = context(acl);
		set(narrow, orders, "declaredColumns", "id, amount");
		set(narrow, orders, "comment", "two columns");
		assertEquals(List.of("ALTER VIRTUAL TABLE t008cat.\"Order Items\" SET COLUMNS (id, amount)",
		                     "COMMENT ON VIRTUAL TABLE t008cat.\"Order Items\" IS 'two columns'"), script(narrow));
		narrow.saveChanges(MONITOR, new HashMap<>());
		orders.refreshObject(MONITOR);
		assertEquals("id, amount", orders.getDeclaredColumns(MONITOR));
		assertEquals("two columns", orders.getComment());

		// the grants, under the role
		AclRole role = find(acl.getAccessRoles(MONITOR), GRANTEE);
		if (role == null) {
			acl.refreshObject(MONITOR);
			role = find(acl.getAccessRoles(MONITOR), GRANTEE);
		}
		assertNotNull(role);
		DBECommandContext grant = context(acl);
		AclCatalogGrant onCatalog = create(grant, AclCatalogGrant.class, role);
		set(grant, onCatalog, "name", CATALOG);
		set(grant, onCatalog, "capSelect", true);
		set(grant, onCatalog, "main", true);
		assertEquals(List.of("GRANT CATALOG t008cat TO ROLE \"t008 Grantee\" WITH (select) MAIN"), script(grant));
		grant.saveChanges(MONITOR, new HashMap<>());
		onCatalog.setPersisted(true);
		onCatalog.refreshObject(MONITOR);
		assertTrue(onCatalog.isCapSelect());
		assertFalse(onCatalog.isCapInsert());

		DBECommandContext widen = context(acl);
		set(widen, onCatalog, "capInsert", true);
		set(widen, onCatalog, "main", false);
		assertEquals(List.of("ALTER GRANT CATALOG t008cat TO ROLE \"t008 Grantee\" SET CAPS '{\"select\": true, \"insert\": true}'",
		                     "ALTER GRANT CATALOG t008cat TO ROLE \"t008 Grantee\" SET MAIN false"), script(widen));
		widen.saveChanges(MONITOR, new HashMap<>());
		onCatalog.refreshObject(MONITOR);
		assertTrue(onCatalog.isCapInsert());
		assertFalse(onCatalog.isMain());

		DBECommandContext object = context(acl);
		AclObjectGrant onTable = create(object, AclObjectGrant.class, role);
		set(object, onTable, "catalog", CATALOG);
		set(object, onTable, "object", "Order Items");
		set(object, onTable, "capSelect", true);
		set(object, onTable, "rls", "amount > 1");
		set(object, onTable, "masks", "amount AS 0");
		set(object, onTable, "versions", "ANY");
		assertEquals(List.of("GRANT OBJECT t008cat.\"Order Items\" TO ROLE \"t008 Grantee\" WITH (select) RLS 'amount > 1' "
		                     + "MASK 'amount AS 0' VERSIONS 'ANY'"), script(object));
		object.saveChanges(MONITOR, new HashMap<>());
		onTable.setPersisted(true);
		onTable.refreshObject(MONITOR);
		assertEquals("amount > 1", onTable.getRls());
		String masked = onTable.getMasks();
		assertTrue(masked, masked.startsWith("amount AS "));

		// spec 011: a grant is written whole - a change of its RLS keeps the mask and the versions the node holds
		DBECommandContext narrowRows = context(acl);
		set(narrowRows, onTable, "rls", "amount > 2");
		narrowRows.saveChanges(MONITOR, new HashMap<>());
		onTable.refreshObject(MONITOR);
		Map<String, Object> written = rows(acl, PlatformSql.view("object_grants", "role", GRANTEE)).get(0);
		assertEquals("amount > 2", written.get("rls"));
		assertEquals(masked, onTable.getMasks());
		assertEquals("ANY", written.get("versions"));

		// review: a mask written on the node meanwhile is named before a save of another property - the save writes the
		// grant whole, so it would take the mask away
		run(acl, "GRANT OBJECT t008cat.\"Order Items\" TO ROLE \"t008 Grantee\" WITH (select) RLS 'amount > 2' "
		         + "MASK 'amount AS -1' VERSIONS 'ANY'");
		Map<String, String[]> moved = onTable.changedOnTheNode(MONITOR, java.util.Set.of("capInsert"));
		assertTrue("the mask written meanwhile: " + moved.keySet(), moved.containsKey("masks"));
		assertFalse(moved.containsKey("rls"));
		onTable.refreshObject(MONITOR);

		DBECommandContext revoke = context(acl);
		delete(revoke, onTable);
		assertEquals(List.of("REVOKE OBJECT t008cat.\"Order Items\" FROM ROLE \"t008 Grantee\""), script(revoke));
		revoke.saveChanges(MONITOR, new HashMap<>());
		assertTrue(rows(acl, PlatformSql.view("object_grants", "role", GRANTEE)).isEmpty());

		// the catalog is held by a grant: dropping it is refused by the node, which names the role
		DBECommandContext dropCatalog = context(acl);
		delete(dropCatalog, catalog);
		try {
			dropCatalog.saveChanges(MONITOR, new HashMap<>());
			fail("a catalog a role holds a grant on is dropped only with CASCADE");
		} catch (DBException e) {
			assertTrue(e.getMessage(), e.getMessage().contains(GRANTEE));
		}
	}

	@Test
	public void aCatalogAdministratorEditsItsOwnCatalogOnly() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = curator();
		AclVirtualCatalog scratch = find(acl.getAccessCatalogs(MONITOR), "scratch");
		assertNotNull("the curator's catalog is listed", scratch);
		DBECommandContext own = context(acl);
		AclRelation table = create(own, AclRelation.class, scratch);
		set(own, table, "name", "t008_mine");
		set(own, table, "phys", "memory.main.orders");
		own.saveChanges(MONITOR, new HashMap<>());
		assertEquals(1, rows(steward(), PlatformSql.view("relations", "catalog", "scratch", "name", "t008_mine")).size());
		run(steward(), "DROP VIRTUAL TABLE scratch.t008_mine");

		// another catalog: not offered (console_info: it administers scratch only) - and the node refuses the statement
		AclVirtualCatalog sales = new AclVirtualCatalog(acl, acl, Map.of("catalog", "sales"));
		DBEObjectMaker<AclRelation, DBSObject> maker = DBWorkbench.getPlatform().getEditorsRegistry()
		    .getObjectManager(AclRelation.class, DBEObjectMaker.class);
		assertFalse("Create is not offered in a catalog it does not administer", maker.canCreateObject(sales));
		assertFalse("nor is Create New Role", DBWorkbench.getPlatform().getEditorsRegistry()
		    .getObjectManager(AclRole.class, DBEObjectMaker.class).canCreateObject(acl));
		try {
			run(acl, "CREATE VIRTUAL TABLE sales.t008_theirs AS memory.main.orders");
			fail("a catalog admin writes only its catalogs");
		} catch (Exception e) {
			assertTrue(rows(steward(), PlatformSql.view("relations", "catalog", "sales", "name", "t008_theirs")).isEmpty());
		}
	}

	/** A save whose second statement is refused says the first ran (a management batch is not atomic). */
	@Test
	public void aRefusalSaysWhatRanBeforeIt() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		AclVirtualCatalog scratch = find(acl.getAccessCatalogs(MONITOR), "scratch");
		assertNotNull(scratch);
		DBECommandContext context = context(acl);
		AclRelation table = create(context, AclRelation.class, scratch);
		set(context, table, "name", "t008_half");
		set(context, table, "phys", "memory.main.orders");
		table.setAliasTypes("bogus"); // the list offers base / keep: a value the node refuses, set past it
		try {
			context.saveChanges(MONITOR, new HashMap<>());
			fail("SET TYPES (aliases = bogus) is refused");
		} catch (DBException e) {
			String said = e.getMessage();
			assertTrue(said, said.contains("Applied before it"));
			assertTrue(said, said.contains("CREATE VIRTUAL TABLE scratch.t008_half AS memory.main.orders"));
		} finally {
			run(acl, "DROP VIRTUAL TABLE IF EXISTS scratch.t008_half");
		}
	}

	/** Spec 008.1 addendum: a grant checked with the node (platform.check_grant) before it is written. */
	@Test
	public void aGrantIsCheckedBeforeItIsWritten() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		AclRole analyst = find(acl.getAccessRoles(MONITOR), "analyst");
		assertNotNull(analyst);
		AclObjectGrant orders = find(analyst.getObjectGrants(MONITOR), "sales.orders");
		assertNotNull("dev/node.sh grants analyst sales.orders", orders);
		List<String> columns = new ArrayList<>();
		for (Map<String, Object> row : orders.check(MONITOR, orders.getRls(), "", "")) {
			if ("column".equals(String.valueOf(row.get("item")))) {
				columns.add(String.valueOf(row.get("name")));
			}
		}
		assertEquals("no list: every column the object exposes", List.of("id", "tenant", "amount"), columns);
		String status = null;
		String message = null;
		for (Map<String, Object> row : orders.check(MONITOR, "nope > 1", "", "")) {
			if ("rls".equals(String.valueOf(row.get("item")))) {
				status = String.valueOf(row.get("status"));
				message = String.valueOf(row.get("message"));
			}
		}
		assertEquals("refused", status);
		assertTrue(message, message.contains("does not bind against it"));
		String mask = null;
		for (Map<String, Object> row : orders.check(MONITOR, "", "id, amount", "amount AS 0")) {
			if ("column".equals(String.valueOf(row.get("item"))) && "amount".equals(String.valueOf(row.get("name")))) {
				mask = String.valueOf(row.get("message"));
			}
		}
		assertTrue("a mask is answered with its column: " + mask, mask != null && mask.contains("0"));
		assertEquals("nothing written", "tenant = acl_claim('tenant')",
		             rows(acl, PlatformSql.view("object_grants", "role", "analyst", "object", "orders")).get(0).get("rls"));
	}

	/** Spec 008.2: schemas, functions, references; a table's source columns; a finding repaired by its alternative. */
	@Test
	public void schemasFunctionsReferencesAndARepair() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		run(acl, "CREATE VIRTUAL CATALOG IF NOT EXISTS t008b");
		acl.refreshObject(MONITOR);
		AclVirtualCatalog catalog = find(acl.getAccessCatalogs(MONITOR), "t008b");
		assertNotNull(catalog);

		DBECommandContext context = context(acl);
		AclVirtualSchema alias = create(context, AclVirtualSchema.class, catalog);
		set(context, alias, "name", "raw.eu");
		set(context, alias, "physPath", "memory.raw_eu");
		set(context, alias, "comment", "eu");
		assertEquals(List.of("CREATE VIRTUAL SCHEMA t008b.raw.eu AS memory.raw_eu COMMENT 'eu'"), script(context));
		context.saveChanges(MONITOR, new HashMap<>());
		DBECommandContext expand = context(acl);
		AclVirtualSchema expansion = create(expand, AclVirtualSchema.class, catalog);
		set(expand, expansion, "name", "cur");
		set(expand, expansion, "kind", "expansion");
		set(expand, expansion, "physPath", "memory.raw_eu");
		expand.saveChanges(MONITOR, new HashMap<>());
		assertEquals("one record per object of the source", 1,
		             rows(acl, PlatformSql.view("relations", "catalog", "t008b", "name", "cur.events")).size());
		// spec 021: the objects a schema at a time, main first; a declared schema with no object of its own is there too
		catalog.refreshObject(MONITOR);
		assertEquals(List.of("main", "cur", "raw.eu"), catalog.getObjectSchemas(MONITOR).stream().map(AclObjectSchema::getName).toList());
		AclObjectSchema cur = find(catalog.getObjectSchemas(MONITOR), "cur");
		assertEquals(List.of("cur.events"), cur.getRelations(MONITOR).stream().map(AclRelation::getName).toList());
		assertEquals("t008b", cur.getRelations(MONITOR).get(0).catalog());
		assertTrue(find(catalog.getObjectSchemas(MONITOR), "main").getRelations(MONITOR).isEmpty());
		DBECommandContext inSchema = context(acl);
		AclRelation made = create(inSchema, AclRelation.class, cur);
		assertEquals("a new object's name goes on from its schema", "cur.", made.getName());
		set(inSchema, made, "name", "cur.again");
		set(inSchema, made, "phys", "memory.raw_eu.events");
		assertEquals(List.of("CREATE VIRTUAL TABLE t008b.cur.again AS memory.raw_eu.events"), script(inSchema));
		inSchema.saveChanges(MONITOR, new HashMap<>());
		cur.refreshObject(MONITOR);
		assertEquals(2, cur.getRelations(MONITOR).size());
		AclReferenceEntry from = create(context(acl), AclReferenceEntry.class, cur);
		assertEquals("a reference's from side goes on from its schema", "cur.", from.getFromObject());
		assertFalse("its own name does not", String.valueOf(from.getName()).startsWith("cur"));
		run(acl, "DROP VIRTUAL TABLE t008b.cur.again");
		run(acl, expansion.refreshStatement(true)); // what Refresh from the source… runs
		// a record that declares no list shows its source's columns under Columns (the owner's raw.events)
		AclRelation events = new AclRelation(acl, catalog, rows(acl, PlatformSql.view("relations", "catalog", "t008b", "name", "cur.events")).get(0));
		assertFalse("the source's columns", events.getExposedColumns(MONITOR).isEmpty());
		assertNotNull(events.getExposedColumns(MONITOR).get(0).getType());

		DBECommandContext functions = context(acl);
		AclFunctionEntry macro = create(functions, AclFunctionEntry.class, catalog);
		set(functions, macro, "name", "big");
		set(functions, macro, "params", "m INTEGER");
		set(functions, macro, "template", "SELECT id FROM memory.main.orders WHERE amount >= acl_arg(1)");
		functions.saveChanges(MONITOR, new HashMap<>());
		macro.setPersisted(true);
		macro.refreshObject(MONITOR);
		DBECommandContext change = context(acl);
		set(change, macro, "template", "SELECT id, amount FROM memory.main.orders WHERE amount >= acl_arg(1)");
		set(change, macro, "comment", "the big ones");
		assertEquals(List.of("ALTER VIRTUAL TABLE FUNCTION t008b.big SET MACRO SELECT id, amount FROM memory.main.orders WHERE amount >= acl_arg(1)",
		                     "COMMENT ON VIRTUAL TABLE FUNCTION t008b.big IS 'the big ones'"), script(change));
		change.saveChanges(MONITOR, new HashMap<>());
		assertEquals("the big ones", rows(acl, PlatformSql.view("functions", "catalog", "t008b", "name", "big")).get(0).get("comment"));

		run(acl, "CREATE VIRTUAL TABLE t008b.orders AS memory.main.orders");
		run(acl, "CREATE VIRTUAL TABLE t008b.orders2 AS memory.main.orders");
		DBECommandContext reference = context(acl);
		AclReferenceEntry ref = create(reference, AclReferenceEntry.class, catalog);
		set(reference, ref, "name", "same_order");
		set(reference, ref, "fromObject", "orders");
		set(reference, ref, "toObject", "orders2");
		set(reference, ref, "pairs", "id = id");
		set(reference, ref, "cardinality", "one_to_one");
		reference.saveChanges(MONITOR, new HashMap<>());
		ref.setPersisted(true);
		ref.refreshObject(MONITOR);
		DBECommandContext hint = context(acl);
		set(hint, ref, "optional", true);
		hint.saveChanges(MONITOR, new HashMap<>());
		assertEquals(Boolean.TRUE, rows(acl, PlatformSql.view("references", "catalog", "t008b", "name", "same_order")).get(0).get("optional"));

		// the Column list tab reads the source's columns
		AclRelation orders = new AclRelation(acl, catalog, rows(acl, PlatformSql.view("relations", "catalog", "t008b", "name", "orders")).get(0));
		List<String> names = new ArrayList<>();
		for (String[] column : orders.physicalColumns(MONITOR)) {
			names.add(column[0]);
		}
		assertEquals(List.of("id", "tenant", "amount"), names);

		// a finding and its repair: a table over nothing, dropped by the repair's alternative
		run(acl, "CREATE VIRTUAL TABLE t008b.ghost AS memory.main.t008_none");
		AclFinding ghost = null;
		for (AclFinding finding : catalog.getFindings(MONITOR)) {
			if ("ghost".equals(finding.object())) {
				ghost = finding;
			}
		}
		assertNotNull("check finds the ghost", ghost);
		List<String> repairs = ghost.repairs();
		assertEquals("DROP VIRTUAL TABLE t008b.ghost", repairs.get(repairs.size() - 1));
		run(acl, repairs.get(repairs.size() - 1));
		assertTrue(rows(acl, PlatformSql.view("relations", "catalog", "t008b", "name", "ghost")).isEmpty());
	}

	/** Spec 008.2b: identity, function categories and grants, resource groups - and what policy is not offered. */
	@Test
	public void identityFunctionsAndGroups() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		identityCleanUp(acl); // a run that stopped half way
		run(acl, "CREATE ROLE IF NOT EXISTS t008_mapped");
		DBECommandContext context = context(acl);
		AclIssuer issuer = create(context, AclIssuer.class, acl);
		set(context, issuer, "name", "t008_issuer");
		set(context, issuer, "url", "https://t008.example/realms/x");
		context.saveChanges(MONITOR, new HashMap<>());
		issuer.setPersisted(true);
		issuer.refreshObject(MONITOR);

		DBECommandContext clients = context(acl);
		AclClient client = create(clients, AclClient.class, issuer);
		set(clients, client, "name", "t008_client");
		set(clients, client, "audiences", "'account'");
		set(clients, client, "rolesFrom", "'roles'");
		set(clients, client, "requires", "tier = 'gold'");
		set(clients, client, "clientId", "t008-desktop");
		clients.saveChanges(MONITOR, new HashMap<>());
		client.setPersisted(true);
		client.refreshObject(MONITOR);
		assertEquals("read back in the grammar's syntax", "tier = 'gold'", client.getRequires());
		DBECommandContext change = context(acl);
		set(change, client, "requires", "");
		set(change, client, "unmapped", "as_role");
		assertEquals(List.of("ALTER CLIENT t008_client SET REQUIRE ()", "ALTER CLIENT t008_client SET UNMAPPED AS ROLE"),
		             script(change));
		change.saveChanges(MONITOR, new HashMap<>());
		Map<String, Object> stored = rows(acl, PlatformSql.view("clients", "name", "t008_client")).get(0);
		assertEquals("as_role", stored.get("unmapped"));

		DBECommandContext half = context(acl); // a mapping missing its scope says so - never an NPE
		AclRoleMapping unnamed = create(half, AclRoleMapping.class, acl);
		set(half, unnamed, "externalValue", "t008");
		set(half, unnamed, "role", "t008_mapped");
		try {
			script(half);
			fail("a mapping without its client or issuer");
		} catch (DBException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("the scope name (a client or an issuer) is required"));
		}
		DBECommandContext map = context(acl);
		AclRoleMapping mapping = create(map, AclRoleMapping.class, acl);
		set(map, mapping, "externalValue", "t008");
		set(map, mapping, "scopeName", "t008_client");
		set(map, mapping, "role", "t008_mapped");
		map.saveChanges(MONITOR, new HashMap<>());
		assertEquals(1, rows(acl, PlatformSql.view("role_mappings", "role", "t008_mapped")).size());
		mapping.setPersisted(true);
		DBECommandContext unmap = context(acl);
		delete(unmap, mapping);
		unmap.saveChanges(MONITOR, new HashMap<>());
		assertTrue(rows(acl, PlatformSql.view("role_mappings", "role", "t008_mapped")).isEmpty());

		DBECommandContext categories = context(acl);
		AclFunctionCategory category = create(categories, AclFunctionCategory.class, acl);
		set(categories, category, "name", "t008_cat");
		categories.saveChanges(MONITOR, new HashMap<>());
		category.setPersisted(true);
		category.refreshObject(MONITOR);
		DBECommandContext members = context(acl);
		AclCategoryMember member = create(members, AclCategoryMember.class, category);
		set(members, member, "function", "lower");
		members.saveChanges(MONITOR, new HashMap<>());
		assertEquals(1, rows(acl, PlatformSql.view("function_category_members", "category", "t008_cat")).size());
		DBECommandContext grants = context(acl);
		AclFunctionGrant grant = create(grants, AclFunctionGrant.class, acl);
		set(grants, grant, "role", "t008_mapped");
		set(grants, grant, "category", "t008_cat");
		grants.saveChanges(MONITOR, new HashMap<>());
		assertEquals(Boolean.TRUE, rows(acl, PlatformSql.view("function_grants", "role", "t008_mapped")).get(0).get("allowed"));

		DBECommandContext groups = context(acl);
		AclResourceGroup group = create(groups, AclResourceGroup.class, acl);
		set(groups, group, "name", "t008_group");
		set(groups, group, "maxSessions", "5");
		groups.saveChanges(MONITOR, new HashMap<>());
		group.setPersisted(true);
		group.refreshObject(MONITOR);
		DBECommandContext limits = context(acl);
		set(limits, group, "maxSessions", "7");
		set(limits, group, "comment", "t008");
		limits.saveChanges(MONITOR, new HashMap<>());
		Map<String, Object> groupRow = rows(acl, PlatformSql.view("resource_groups", "group", "t008_group")).get(0);
		assertEquals("7", String.valueOf(groupRow.get("max_sessions")));
		AclRole mapped = find(acl.getAccessRoles(MONITOR), "t008_mapped");
		if (mapped == null) {
			acl.refreshObject(MONITOR);
			mapped = find(acl.getAccessRoles(MONITOR), "t008_mapped");
		}
		DBECommandContext bind = context(acl);
		AclRoleGroup bound = create(bind, AclRoleGroup.class, mapped);
		set(bind, bound, "name", "t008_group");
		bind.saveChanges(MONITOR, new HashMap<>());
		assertEquals(1, rows(acl, PlatformSql.view("role_resource_groups", "role", "t008_mapped")).size());

		// the bundles and the grants on platform are passthrough's: not offered to policy, refused by the node
		DBEObjectMaker<AclAdminScope, DBSObject> scopes = DBWorkbench.getPlatform().getEditorsRegistry()
		    .getObjectManager(AclAdminScope.class, DBEObjectMaker.class);
		assertFalse("GRANT ADMIN is not offered to policy", scopes.canCreateObject(mapped));
		try {
			run(acl, "GRANT ADMIN observe TO ROLE t008_mapped");
			fail("policy hands out no bundle");
		} catch (Exception expected) {
			assertTrue(rows(acl, PlatformSql.view("admins", "role", "t008_mapped")).isEmpty());
		}
	}

	/**
	 * Spec 016: a role's, a group's and a grant's scripts set and dropped through their managers, a session script
	 * tried; a source's cache reset level set and back to the default; the refresh not offered to the policy bundle.
	 */
	@Test
	public void scriptsAndASourcesCacheReset() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		run(acl, "DROP RESOURCE GROUP IF EXISTS t016_group");
		run(acl, "DROP ROLE IF EXISTS t016_role");
		run(acl, "CREATE ROLE t016_role");
		run(acl, "CREATE RESOURCE GROUP t016_group (max_sessions 0)");
		run(acl, "GRANT RESOURCE GROUP t016_group TO ROLE t016_role");
		try {
			acl.refreshObject(MONITOR);
			AclRole role = find(acl.getAccessRoles(MONITOR), "t016_role");
			assertNotNull(role);
			DBECommandContext roleScripts = context(acl);
			set(roleScripts, role, AclScriptedObject.SESSION_SCRIPT, "SET VARIABLE t016 = 'role'");
			set(roleScripts, role, AclScriptedObject.CALL_SCRIPT, "SET VARIABLE t016c = 1");
			set(roleScripts, role, AclScriptedObject.CALL_ON_ERROR, "continue");
			assertEquals(List.of("ALTER ROLE t016_role SET SESSION SCRIPT 'SET VARIABLE t016 = ''role'''",
			                     "ALTER ROLE t016_role SET USER CONTEXT SCRIPT 'SET VARIABLE t016c = 1' ON ERROR CONTINUE"),
			             script(roleScripts));
			roleScripts.saveChanges(MONITOR, new HashMap<>());
			Map<String, Object> stored = rows(acl, PlatformSql.view("roles", "role", "t016_role")).get(0);
			assertEquals("SET VARIABLE t016 = 'role'", stored.get("session_script"));
			assertEquals("continue", stored.get("call_on_error"));
			role.refreshObject(MONITOR);
			assertEquals("SET VARIABLE t016 = 'role'", role.getSessionScript());

			// a trial: the role's session, its edited script in place - nothing stored
			List<Map<String, Object>> trial = role.trySessionScript(MONITOR, "SELECT error('t016')", "fail", "");
			String said = trial.stream().map(AclScriptedObject::trialLine).reduce("", (x, y) -> x + y + "\n");
			assertTrue(said, said.contains("(edited): ") && said.contains("t016"));
			assertTrue(said, said.contains("session: refused"));
			assertEquals("SET VARIABLE t016 = 'role'",
			             rows(acl, PlatformSql.view("roles", "role", "t016_role")).get(0).get("session_script"));

			// the grant's script, then dropped by emptying it
			AclRoleGroup grant = find(role.getResourceGroups(MONITOR), "t016_group");
			assertNotNull(grant);
			DBECommandContext grantScripts = context(acl);
			set(grantScripts, grant, AclScriptedObject.SESSION_SCRIPT, "SET VARIABLE t016g = 1");
			assertEquals(List.of("ALTER RESOURCE GROUP t016_group FOR ROLE t016_role SET SESSION SCRIPT "
			                     + "'SET VARIABLE t016g = 1'"), script(grantScripts));
			grantScripts.saveChanges(MONITOR, new HashMap<>());
			grant.refreshObject(MONITOR);
			assertEquals("SET VARIABLE t016g = 1", grant.getSessionScript());
			DBECommandContext dropIt = context(acl);
			set(dropIt, grant, AclScriptedObject.SESSION_SCRIPT, "");
			assertEquals(List.of("ALTER RESOURCE GROUP t016_group FOR ROLE t016_role DROP SESSION SCRIPT"), script(dropIt));
			dropIt.saveChanges(MONITOR, new HashMap<>());
			assertNull(rows(acl, PlatformSql.view("role_resource_groups", "group", "t016_group", "role", "t016_role"))
			               .get(0).get("session_script"));

			// the group's own; its trial names the session's role
			AclResourceGroup group = find(acl.getAccessResourceGroups(MONITOR), "t016_group");
			assertNotNull(group);
			DBECommandContext groupScripts = context(acl);
			set(groupScripts, group, AclScriptedObject.SESSION_SCRIPT, "SET VARIABLE t016r = 1");
			set(groupScripts, group, AclScriptedObject.SESSION_ON_ERROR, "continue");
			groupScripts.saveChanges(MONITOR, new HashMap<>());
			assertEquals("continue", rows(acl, PlatformSql.view("resource_groups", "group", "t016_group")).get(0)
			                             .get("session_on_error"));
			List<Map<String, Object>> groupTrial = group.trySessionScript(MONITOR, "SELECT 1", "fail", "t016_role");
			assertTrue(groupTrial.stream().anyMatch(r -> "session".equals(r.get("level")) && Boolean.TRUE.equals(r.get("ok"))));

			// a source's cache reset: the default database's TABLE level, its own and back to the default
			AclSource memory = find(acl.getAccessSources(MONITOR), "memory");
			assertNotNull("the default database is a source", memory);
			assertTrue(memory.hasLevels());
			assertFalse(memory.isOwn("TABLE"));
			DBECommandContext reset = context(acl);
			set(reset, memory, "tableOwn", true);
			set(reset, memory, "tableReset", "SELECT 't016'");
			assertEquals(List.of("ALTER SOURCE memory SET CACHE RESET TABLE 'SELECT ''t016'''"), script(reset));
			reset.saveChanges(MONITOR, new HashMap<>());
			memory.refreshObject(MONITOR);
			assertTrue(memory.isOwn("TABLE"));
			assertEquals("SELECT 't016'", memory.getReset("TABLE"));
			DBECommandContext back = context(acl);
			set(back, memory, "tableOwn", false);
			assertEquals(List.of("ALTER SOURCE memory DROP CACHE RESET TABLE"), script(back));
			back.saveChanges(MONITOR, new HashMap<>());
			memory.refreshObject(MONITOR);
			assertFalse(memory.isOwn("TABLE"));

			// the refresh is the cluster bundle's: not offered to policy
			assertFalse(acl.console().mayCall(memory.operationFunction(AclSource.REFRESH), null));
		} finally {
			run(acl, "ALTER SOURCE memory DROP CACHE RESET");
			run(acl, "DROP RESOURCE GROUP IF EXISTS t016_group");
			run(acl, "DROP ROLE IF EXISTS t016_role");
		}
	}

	@Test
	public void anOrdinaryRoleIsOfferedNoEditor() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = (AclDataSource) LiveTreeTest.analyst().getDataSource();
		DBEObjectMaker<?, ?> maker = DBWorkbench.getPlatform().getEditorsRegistry().getObjectManager(AclRole.class,
		                                                                                         DBEObjectMaker.class);
		assertFalse("no console_info, no editor", maker.canCreateObject(acl));
	}

	@Test
	public void aManagementWriteIsNotPartOfTheClientsTransaction() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		DBCExecutionContext execution = DBUtils.getDefaultContext(acl, true);
		try (JDBCSession session = (JDBCSession) execution.openSession(MONITOR, DBCExecutionPurpose.UTIL, "t008 txn")) {
			java.sql.Connection connection = session.getOriginal();
			boolean auto = connection.getAutoCommit();
			try {
				connection.setAutoCommit(false);
				try (java.sql.Statement statement = connection.createStatement()) {
					statement.execute("CREATE ROLE t008_txn");
				}
				connection.rollback();
			} finally {
				connection.setAutoCommit(auto);
			}
		}
		assertEquals("applied whatever the client's transaction did (spec 008 section 3)", 1,
		             rows(acl, PlatformSql.view("roles", "role", "t008_txn")).size());
	}
}
