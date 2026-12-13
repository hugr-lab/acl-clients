package org.jkiss.dbeaver.ext.acl.model;

import java.sql.Array;
import java.sql.SQLException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.ext.generic.model.GenericDataSource;
import org.jkiss.dbeaver.ext.generic.model.meta.GenericMetaModel;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCPreparedStatement;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCResultSet;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCSession;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.ext.acl.model.access.*;

/**
 * A connection to a node: Generic's, plus what `platform.console_info()` answered at connect (spec 007.2) - read once,
 * on the user's own connection (data mode, no view-as); a principal with no administration is refused it (one
 * recorded denial per connect), and then no console action is shown. Our dialect is passed here - Generic's
 * createDataSourceImpl makes its own, so a connected session used Generic's until 007.2.
 */
public class AclDataSource extends GenericDataSource {
	private static final Log log = Log.getLog(AclDataSource.class);
	// all its columns, read by name: a node older than spec 125 lacks `deployment` and `scopes`
	static final String CONSOLE_SQL = "SELECT * FROM platform.console_info()";

	/** The Main page's "trust the node's certificate" (a provider property - spec 003 addendum). */
	public static final String PROP_TRUST_CERTIFICATE = "acl.trustCertificate";
	/** Spec 014: the Main page's identity provider and client of a browser or device sign-in. */
	public static final String PROP_SIGN_IN_ISSUER = "acl.signInIssuer";
	public static final String PROP_SIGN_IN_CLIENT = "acl.signInClient";
	/** Spec 015: how the connection signs in ({@link SignInMode}). */
	public static final String PROP_SIGN_IN_MODE = "acl.signInMode";

	private volatile ConsoleInfo console;

	public AclDataSource(@NotNull DBRProgressMonitor monitor, @NotNull DBPDataSourceContainer container,
	                     @NotNull GenericMetaModel metaModel) throws DBException {
		super(monitor, container, metaModel, new AclSQLDialect());
	}

	@Override
	public void initialize(@NotNull DBRProgressMonitor monitor) throws DBException {
		super.initialize(monitor);
		// a console's copy is prefixed and a view-as one is the role's: neither reads it (nor records a denial)
		DBPConnectionConfiguration configuration = getContainer().getConnectionConfiguration();
		String mode = configuration.getProperty("acl.mode");
		boolean data = mode == null || mode.isEmpty() || "data".equals(mode);
		String viewAs = configuration.getProperty("acl.viewAs");
		readsConsole = data && (viewAs == null || viewAs.isEmpty());
		console = readsConsole ? readConsole(monitor) : null;
	}

	/** Whether this connection reads console_info at all (data mode, no view-as). */
	private boolean readsConsole;

	/** Whether the connection trusts the node's certificate unchecked (the Main page's TLS choice). */
	public static boolean trustsCertificate(DBPConnectionConfiguration configuration) {
		return "true".equals(configuration.getProviderProperty(PROP_TRUST_CERTIFICATE));
	}

	/**
	 * What the Main page's choices add to the driver's properties: {@code disableCertificateVerification=true} when it
	 * trusts the certificate, the sign-in mode as {@code flow} / {@code account} (spec 015), and the identity provider
	 * it picked as {@code issuer} / {@code client} (spec 014) -
	 * before the user's own driver properties, which win (DBeaver fills them after these).
	 */
	public static java.util.Map<String, String> internalProperties(DBPConnectionConfiguration configuration) {
		java.util.Map<String, String> out = new java.util.HashMap<>();
		if (trustsCertificate(configuration)) {
			out.put("disableCertificateVerification", "true");
		}
		SignInMode mode = SignInMode.of(configuration.getProviderProperty(PROP_SIGN_IN_MODE));
		if (mode.flow != null) {
			out.put("flow", mode.flow);
		}
		if (mode.account != null) {
			out.put("account", mode.account);
		}
		String issuer = configuration.getProviderProperty(PROP_SIGN_IN_ISSUER);
		if (mode.picksProvider() && issuer != null && !issuer.isEmpty()) {
			out.put("issuer", issuer);
			String client = configuration.getProviderProperty(PROP_SIGN_IN_CLIENT);
			if (client != null && !client.isEmpty()) {
				out.put("client", client);
			}
		}
		return java.util.Map.copyOf(out);
	}

	@Override
	protected java.util.Map<String, String> getInternalConnectionProperties(@NotNull DBRProgressMonitor monitor,
	    @NotNull org.jkiss.dbeaver.model.connection.DBPDriver driver,
	    @NotNull org.jkiss.dbeaver.model.impl.jdbc.JDBCExecutionContext context, @NotNull String purpose,
	    @NotNull DBPConnectionConfiguration connectionInfo) throws org.jkiss.dbeaver.model.exec.DBCException {
		java.util.Map<String, String> out = new java.util.HashMap<>();
		java.util.Map<String, String> inherited = super.getInternalConnectionProperties(monitor, driver, context, purpose,
		                                                                                connectionInfo);
		if (inherited != null) {
			out.putAll(inherited);
		}
		out.putAll(internalProperties(connectionInfo));
		return out;
	}

	/** What console_info answered at connect; null when it was not read or was refused. */
	@Nullable
	public ConsoleInfo console() {
		return console;
	}

	// --- spec 007.3: the Access control branch - shown only where console_info answered, each folder only where the
	// principal reads its view (the node judges every read again) ------------------------------------------------

	/** Whether the node is a cluster node, or an older one that does not say (spec 125: node-group options). */
	public boolean clusterNode() {
		return console == null || !console.standalone();
	}

	/** Whether the Access control branch is shown: the node answered console_info for this principal. */
	public boolean isAccessControl() {
		return console != null;
	}

	/** Whether the principal reads platform's view (a folder's visibleIf). */
	public boolean shows(String view) {
		return console != null && console.myViews().contains(view);
	}

	/** Whether the principal may call platform's function (a folder's visibleIf). */
	public boolean calls(String function) {
		return console != null && console.myFunctions().contains(function);
	}

	private final java.util.Map<String, List<?>> access = new java.util.HashMap<>();

	@SuppressWarnings("unchecked")
	private synchronized <T> List<T> accessRows(DBRProgressMonitor monitor, String key, String sql,
	                                             java.util.function.Function<java.util.Map<String, Object>, T> make)
	    throws DBException {
		return accessRows(monitor, key, sql, make, null);
	}

	/** A name as the node compares it (duckdb-acl spec 116: one ASCII fold). */
	private static String asciiFold(String name) {
		StringBuilder out = new StringBuilder(name.length());
		for (char c : name.toCharArray()) {
			out.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
		}
		return out.toString();
	}

	/** A list read once (until a refresh): one statement's rows made into objects, or {@code read}'s when given. */
	@SuppressWarnings("unchecked")
	private synchronized <T> List<T> accessRows(DBRProgressMonitor monitor, String key, String sql,
	                                             java.util.function.Function<java.util.Map<String, Object>, T> make,
	                                             AclPlatformObject.StoredRead<List<T>> read) throws DBException {
		List<?> cached = access.get(key);
		if (cached == null) {
			List<T> made = new java.util.ArrayList<>();
			if (read != null) {
				made.addAll(read.read());
			} else {
				for (java.util.Map<String, Object> each : platformRows(monitor, sql)) {
					made.add(make.apply(each));
				}
			}
			cached = made;
			access.put(key, cached);
		}
		return (List<T>) cached;
	}

	/** The rows of one platform statement, by lower-case column name. */
	public List<java.util.Map<String, Object>> platformRows(DBRProgressMonitor monitor, String sql) throws DBException {
		List<java.util.Map<String, Object>> rows = new java.util.ArrayList<>();
		try (JDBCSession session = DBUtils.openMetaSession(monitor, this, "Read the access control");
		     JDBCPreparedStatement statement = session.prepareStatement(sql);
		     JDBCResultSet rs = statement.executeQuery()) {
			java.sql.ResultSetMetaData meta = rs.getMetaData();
			while (rs.next()) {
				java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
				for (int i = 1; i <= meta.getColumnCount(); i++) {
					row.put(meta.getColumnLabel(i).toLowerCase(java.util.Locale.ROOT), rs.getObject(i));
				}
				rows.add(row);
			}
		} catch (java.sql.SQLException e) {
			throw new DBException("duckdb-acl: " + e.getMessage(), e);
		}
		return rows;
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclRole> getAccessRoles(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "roles", PlatformSql.view("roles"), r -> new AclRole(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclVirtualCatalog> getAccessCatalogs(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "catalogs", PlatformSql.view("catalogs"), r -> new AclVirtualCatalog(this, this, r));
	}

	/**
	 * The node's attached sources, as it lists them to an administrator (duckdb-acl spec 118.3: `platform.attached.<alias>`
	 * - never the policy store or a secrets service) - never derived here; with each its cache reset levels, and the
	 * databases only bound here (a reset script written for them, attached on other nodes), where the node shows
	 * `platform.source_cache_resets` (spec 016; duckdb-acl spec 215).
	 */
	@org.jkiss.dbeaver.model.meta.Association
	public List<AclSource> getAccessSources(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "sources", null, null, () -> {
			java.util.Map<String, java.util.Map<String, Object>> rows = new java.util.LinkedHashMap<>();
			for (java.util.Map<String, Object> each : platformRows(monitor,
			    "SELECT schema_name AS source FROM information_schema.schemata WHERE catalog_name = 'platform'"
			        + " AND schema_name LIKE 'attached.%' ORDER BY schema_name")) {
				// `attached.<alias>` (its schemas are `attached.<alias>.<schema>`): the alias, a part of the key
				List<String> parts = SchemaPath.parts(String.valueOf(each.get("source")));
				if (parts != null && parts.size() == 2) {
					rows.put(asciiFold(parts.get(1)), new java.util.LinkedHashMap<>(java.util.Map.of("source", parts.get(1))));
				}
			}
			if (shows("source_cache_resets")) {
				for (java.util.Map<String, Object> levels :
				     AclSource.byDatabase(platformRows(monitor, PlatformSql.view("source_cache_resets")))) {
					String key = asciiFold(String.valueOf(levels.get("source")));
					java.util.Map<String, Object> listed = rows.get(key);
					if (listed != null) {
						levels.put("source", listed.get("source"));
						listed.putAll(levels);
					} else {
						rows.put(key, levels);
					}
				}
			}
			List<AclSource> sources = new java.util.ArrayList<>();
			for (java.util.Map<String, Object> each : rows.values()) {
				sources.add(new AclSource(this, this, each));
			}
			return sources;
		});
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclIssuer> getAccessIssuers(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "issuers", PlatformSql.view("issuers"), r -> new AclIssuer(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclRoleMapping> getAccessRoleMappings(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "role_mappings", PlatformSql.view("role_mappings"), r -> new AclRoleMapping(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclFunctionCategory> getAccessFunctionCategories(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "function_categories", PlatformSql.view("function_categories"),
		                  r -> new AclFunctionCategory(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclFunctionGrant> getAccessFunctionGrants(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "function_grants", PlatformSql.view("function_grants"),
		                  r -> new AclFunctionGrant(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclResourceGroup> getAccessResourceGroups(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "resource_groups", PlatformSql.view("resource_groups"),
		                  r -> new AclResourceGroup(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclSession> getAccessSessions(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "sessions", PlatformSql.view("sessions"), r -> new AclSession(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclNodeLoad> getAccessNodeLoad(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "node_load", PlatformSql.view("node_load"), r -> new AclNodeLoad(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclNodeDoor> getAccessNodeDoors(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "node_doors", PlatformSql.view("node_doors"), r -> new AclNodeDoor(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclClusterItem> getAccessClusterItems(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "cluster_items", PlatformSql.view("cluster_items"), r -> new AclClusterItem(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclClusterEffective> getAccessClusterEffective(DBRProgressMonitor monitor) throws DBException {
		return accessRows(monitor, "cluster_effective", PlatformSql.view("cluster_effective"),
		                  r -> new AclClusterEffective(this, this, r));
	}

	@org.jkiss.dbeaver.model.meta.Association
	public List<AclDriftEntry> getAccessDrift(DBRProgressMonitor monitor) throws DBException {
		if (console != null && console.standalone()) {
			return List.of(); // a standalone node has no profile to drift from (spec 118.2), and says so (spec 125)
		}
		try {
			return accessRows(monitor, "drift", PlatformSql.view("drift"), r -> new AclDriftEntry(this, this, r));
		} catch (DBException e) {
			// a node older than spec 125 does not say it is standalone; it refuses the view there (spec 118.2): nothing
			if (String.valueOf(e.getMessage()).contains("this node is standalone")) {
				return List.of();
			}
			throw e;
		}
	}

	@Override
	public org.jkiss.dbeaver.model.struct.DBSObject refreshObject(@NotNull DBRProgressMonitor monitor) throws DBException {
		synchronized (this) {
			access.clear();
		}
		if (readsConsole) {
			console = readConsole(monitor); // spec 125: a node whose parts changed is seen without a reconnect
		}
		return super.refreshObject(monitor);
	}

	private ConsoleInfo readConsole(DBRProgressMonitor monitor) {
		try (JDBCSession session = DBUtils.openMetaSession(monitor, this, "Read the console's rights");
		     JDBCPreparedStatement statement = session.prepareStatement(CONSOLE_SQL);
		     JDBCResultSet rs = statement.executeQuery()) {
			if (rs.next()) {
				java.util.Map<String, Object> row = new java.util.HashMap<>();
				java.sql.ResultSetMetaData meta = rs.getMetaData();
				for (int i = 1; i <= meta.getColumnCount(); i++) {
					row.put(meta.getColumnLabel(i).toLowerCase(java.util.Locale.ROOT), rs.getObject(i));
				}
				Object scopes = row.get("scopes");
				Object deployment = row.get("deployment");
				return new ConsoleInfo(strings(row.get("bundles")), strings(row.get("admin_catalogs")),
				                       strings(row.get("my_views")), strings(row.get("my_functions")),
				                       deployment == null ? null : deployment.toString(),
				                       scopes == null ? null : List.copyOf(strings(scopes)));
			}
		} catch (Exception e) {
			log.debug("duckdb-acl: no console info (" + e.getMessage() + ")");
		}
		return null;
	}

	/** A VARCHAR[] as the driver answers it (a java.sql.Array, a list or an array) as a set of strings. */
	static Set<String> strings(Object value) throws SQLException {
		Object[] items = value instanceof Array array ? (Object[]) array.getArray()
		                 : value instanceof Collection<?> list   ? list.toArray()
		                 : value instanceof Object[] plain        ? plain
		                                                          : new Object[0];
		Set<String> out = new LinkedHashSet<>();
		for (Object item : items) {
			if (item != null) {
				out.add(item.toString());
			}
		}
		return out;
	}
}
