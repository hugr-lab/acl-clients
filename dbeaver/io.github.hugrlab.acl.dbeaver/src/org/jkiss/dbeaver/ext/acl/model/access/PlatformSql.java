package org.jkiss.dbeaver.ext.acl.model.access;

/**
 * The statements the Access control branch reads (spec 007.3): one `platform` view or read function each, narrowed to
 * what is expanded - filters as literals (a quote doubled), names as duckdb-quoted identifiers. Never the policy
 * store's own tables.
 */
public final class PlatformSql {
	private PlatformSql() {
	}

	public static String literal(String value) {
		return "'" + value.replace("'", "''") + "'";
	}

	public static String identifier(String name) {
		return "\"" + name.replace("\"", "\"\"") + "\"";
	}

	/** `SELECT * FROM platform."view" WHERE "column" = 'value' AND …` - pairs of column, value. */
	public static String view(String view, String... pairs) {
		StringBuilder sql = new StringBuilder("SELECT * FROM platform.").append(identifier(view));
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			sql.append(i == 0 ? " WHERE " : " AND ").append(identifier(pairs[i])).append(" = ").append(literal(pairs[i + 1]));
		}
		return sql.toString();
	}

	/**
	 * The schemas a catalog's objects lie in, main first (spec 021): the distinct `schema` of each view given, and a
	 * declared schema's path (`schemas`) - an empty one is where the first object goes. The node answers the names alone.
	 */
	public static String objectSchemas(String catalog, java.util.List<String> views) {
		StringBuilder sql = new StringBuilder("SELECT 'main' AS \"schema\"");
		for (String view : views) {
			sql.append(" UNION SELECT ").append("schemas".equals(view) ? "\"path\"" : "\"schema\"").append(" FROM platform.")
			    .append(identifier(view)).append(" WHERE \"catalog\" = ").append(literal(catalog));
		}
		return "SELECT \"schema\" FROM (" + sql + ") ORDER BY \"schema\" <> 'main', \"schema\"";
	}

	/** The names of a catalog's objects an end of a reference may be, in the schemas given: relations, table functions. */
	public static String objectNames(String catalog, java.util.Collection<String> schemas) {
		StringBuilder in = new StringBuilder();
		for (String schema : schemas) {
			in.append(in.length() == 0 ? "" : ", ").append(literal(schema));
		}
		String where = " WHERE \"catalog\" = " + literal(catalog) + " AND \"schema\" IN (" + in + ")";
		return "SELECT \"name\" FROM platform.\"relations\"" + where + " UNION SELECT \"name\" FROM platform.\"functions\""
		       + where + " AND \"kind\" <> 'scalar' ORDER BY 1";
	}

	/** `SELECT * FROM platform."function"('a', 'b')` - a read function in FROM (spec 117 / 120.2). */
	public static String call(String function, String... arguments) {
		StringBuilder sql = new StringBuilder("SELECT * FROM platform.").append(identifier(function)).append('(');
		for (int i = 0; i < arguments.length; i++) {
			sql.append(i == 0 ? "" : ", ").append(literal(arguments[i]));
		}
		return sql.append(')').toString();
	}
}
