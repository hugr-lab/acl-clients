package org.jkiss.dbeaver.ext.acl.model.access;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSObject;

/**
 * A physical source the policy builds over (the first part of a relation's or a schema's physical name) - attached on
 * the node the plugin is connected to, or only bound there (spec 016: a cache reset script written for it, attached on
 * other nodes). Its cache reset scripts (duckdb-acl specs 214 / 215 / 218): per level - TABLE, SCHEMA, SOURCE - the SQL
 * every other node runs after a DDL on it, its own (`set`) or its extension's (`default`), read from
 * `platform.source_cache_resets` (the sql NULL to a reader without the `policy` bundle). Written by `ALTER SOURCE s SET
 * CACHE RESET <level> '<sql>'` ('' = nothing at that level) and `ALTER SOURCE s DROP CACHE RESET <level>` (back to the
 * default), one statement a level; its refresh (an operation): `REFRESH SOURCE s[.<schema>[.<table>]]`.
 */
public class AclSource extends AclPlatformObject implements Operable {
	public static final List<String> LEVELS = List.of("TABLE", "SCHEMA", "SOURCE");
	public static final String REFRESH = "refresh_source";

	public AclSource(AclDataSource dataSource, DBSObject parent, Map<String, Object> row) {
		super(dataSource, parent, row);
	}

	/**
	 * The rows of `platform.source_cache_resets` (one per database and level) as one row per database: `source`,
	 * `type`, `attached`, and `<level>_sql` / `<level>_origin` (level lower-case), in the order the databases came.
	 */
	public static List<Map<String, Object>> byDatabase(List<Map<String, Object>> rows) {
		Map<String, Map<String, Object>> out = new LinkedHashMap<>();
		for (Map<String, Object> each : rows) {
			String database = PlatformValues.text(each.get("database"));
			String level = PlatformValues.text(each.get("level"));
			if (database == null || level == null) {
				continue;
			}
			Map<String, Object> one = out.computeIfAbsent(database, d -> {
				Map<String, Object> made = new LinkedHashMap<>();
				made.put("source", d);
				made.put("type", each.get("type"));
				made.put("attached", each.get("attached"));
				return made;
			});
			String key = level.toLowerCase(Locale.ROOT);
			one.put(key + "_sql", each.get("sql"));
			one.put(key + "_origin", each.get("origin"));
		}
		return new ArrayList<>(out.values());
	}

	@Override
	protected String nameKey() {
		return "source";
	}

	@Override
	@Property(viewable = true, order = 1)
	public String getName() {
		return super.getName();
	}

	@Property(viewable = true, order = 2, name = "Type", description = "The extension it is attached by; empty where it is "
	                                                                     + "not attached on this node")
	public String getType() {
		return text("type");
	}

	@Property(viewable = true, order = 3, name = "Attached here",
	          description = "Attached on this node; otherwise only its cache reset scripts are bound here")
	public boolean isAttached() {
		Object attached = row.get("attached");
		return attached == null || Boolean.TRUE.equals(attached); // a source the attached listing gave, no level read
	}

	/** Whether its cache reset levels were read (the node has `platform.source_cache_resets` and shows it). */
	public boolean hasLevels() {
		return row.containsKey("table_origin");
	}

	private static String key(String level) {
		return level.toLowerCase(Locale.ROOT);
	}

	/** A level's own script is set (`set`) - otherwise its extension's default runs. */
	public boolean isOwn(String level) {
		return edited(key(level) + "Own", "set".equals(text(key(level) + "_origin")));
	}

	public void setOwn(String level, boolean own) {
		edit(key(level) + "Own", own);
	}

	/** The level's script as the node runs it (its own or the default; '' = nothing), or the user's edit. */
	@Nullable
	public String getReset(String level) {
		return edited(key(level) + "Reset", text(key(level) + "_sql"));
	}

	public void setReset(String level, String sql) {
		edit(key(level) + "Reset", sql);
	}

	// the levels as properties - the tab edits them through the editor's command context, as the panel would

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 10, name = "Table reset own")
	public boolean isTableOwn() {
		return isOwn("TABLE");
	}

	public void setTableOwn(boolean own) {
		setOwn("TABLE", own);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 11, name = "Table reset")
	public String getTableReset() {
		return getReset("TABLE");
	}

	public void setTableReset(String sql) {
		setReset("TABLE", sql);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 12, name = "Schema reset own")
	public boolean isSchemaOwn() {
		return isOwn("SCHEMA");
	}

	public void setSchemaOwn(boolean own) {
		setOwn("SCHEMA", own);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 13, name = "Schema reset")
	public String getSchemaReset() {
		return getReset("SCHEMA");
	}

	public void setSchemaReset(String sql) {
		setReset("SCHEMA", sql);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 14, name = "Source reset own")
	public boolean isSourceOwn() {
		return isOwn("SOURCE");
	}

	public void setSourceOwn(boolean own) {
		setOwn("SOURCE", own);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 15, name = "Source reset")
	public String getSourceReset() {
		return getReset("SOURCE");
	}

	public void setSourceReset(String sql) {
		setReset("SOURCE", sql);
	}

	/** Whether this reader is shown the scripts (the `policy` bundle; anyone else reads the levels' origin only). */
	public boolean scriptsShown() {
		return dataSource != null && dataSource.console() != null
		       && dataSource.console().mayCall("set_source_cache_reset", null);
	}

	@Override
	public boolean isEditable() {
		return hasLevels();
	}

	@Override
	public Set<String> functionsFor(Action action) {
		return action == Action.EDIT ? Set.of("set_source_cache_reset", "drop_source_cache_reset") : Set.of();
	}

	@Override
	protected String selfSql() {
		return hasLevels() ? PlatformSql.view("source_cache_resets", "database", getName()) : null;
	}

	@Override
	protected Map<String, Object> selfRow(List<Map<String, Object>> rows) {
		List<Map<String, Object>> one = byDatabase(rows);
		return one.isEmpty() ? null : one.get(0);
	}

	@Override
	protected String stored(DBRProgressMonitor monitor, String id) {
		for (String level : LEVELS) {
			if (id.equals(key(level) + "Own")) {
				return String.valueOf("set".equals(text(key(level) + "_origin")));
			}
			if (id.equals(key(level) + "Reset")) {
				return text(key(level) + "_sql");
			}
		}
		return null;
	}

	@Override
	public List<String> alterStatements(DBRProgressMonitor monitor, Set<String> changed) {
		String alter = "ALTER SOURCE " + AclGrammar.ident(getName());
		List<String> out = new ArrayList<>();
		for (String level : LEVELS) {
			String k = key(level);
			if (!changed.contains(k + "Own") && !changed.contains(k + "Reset")) {
				continue;
			}
			if (isOwn(level)) {
				String sql = getReset(level);
				out.add(alter + " SET CACHE RESET " + level + " " + AclGrammar.literal(sql == null ? "" : sql));
			} else if ("set".equals(text(k + "_origin"))) {
				out.add(alter + " DROP CACHE RESET " + level);
			}
		}
		return out;
	}

	/** Who reads what of it, and why (platform.exposures, spec 120.2) - none where it is not attached here. */
	@Association
	public List<AclExposure> getExposures(DBRProgressMonitor monitor) throws DBException {
		if (!isAttached()) {
			return List.of();
		}
		return children(monitor, "Exposures", PlatformSql.call("exposures", getName()),
		                r -> new AclExposure(dataSource, this, r));
	}

	// --- its refresh: the cache reset on every node, this one too (duckdb-acl spec 214's refresh_source) -------------

	@Override
	public List<String> operation(String kind) {
		if (!REFRESH.equals(kind) || !isAttached()) {
			return List.of();
		}
		String source = "REFRESH SOURCE " + AclGrammar.ident(getName());
		return List.of(source, source + ".<schema>", source + ".<schema>.<table>");
	}

	@Override
	public String operationTitle(String kind) {
		return "Refresh the source";
	}

	@Override
	public String operationExplanation(String kind) {
		return "Reset the source's metadata cache on every node, this one too - after a change made outside acl (a "
		       + "table created in the database itself). The whole source, a schema of it, or a table of that schema.";
	}

	@Override
	public String operationFunction(String kind) {
		return REFRESH;
	}

	@Override
	public boolean operationChangesTree(String kind) {
		return false;
	}
}
