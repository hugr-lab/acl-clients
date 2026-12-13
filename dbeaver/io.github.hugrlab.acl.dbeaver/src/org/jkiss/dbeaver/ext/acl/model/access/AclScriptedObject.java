package org.jkiss.dbeaver.ext.acl.model.access;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSObject;

/**
 * An object the node runs scripts for (spec 016): a role, a resource group, or a role's grant of a group. Each holds a
 * session script (duckdb-acl spec 181: run as the node when a session opens) and a user context script (spec 212: run
 * on each call in the user's context), each with its ON ERROR - the columns `session_script`, `session_on_error`,
 * `call_script`, `call_on_error` of its view, NULL to a reader without the `policy` bundle. Written by `<head> SET
 * SESSION SCRIPT '<sql>' [ON ERROR CONTINUE]` / `DROP SESSION SCRIPT` and `SET | DROP USER CONTEXT SCRIPT`, the head
 * `ALTER ROLE r`, `ALTER RESOURCE GROUP g` or `ALTER RESOURCE GROUP g FOR ROLE r`; FAIL (the default) is not written.
 */
public abstract class AclScriptedObject extends AclPlatformObject {
	public static final String SESSION_SCRIPT = "sessionScript";
	public static final String SESSION_ON_ERROR = "sessionOnError";
	public static final String CALL_SCRIPT = "callScript";
	public static final String CALL_ON_ERROR = "callOnError";
	static final Set<String> SCRIPT_FUNCTIONS = Set.of("set_session_script", "drop_session_script");

	protected AclScriptedObject(AclDataSource dataSource, DBSObject parent, Map<String, Object> row) {
		super(dataSource, parent, row);
	}

	/** The group the scripts are of: '' for a role's own. */
	protected abstract String scriptGroup();

	/** The role the scripts are of: '' for a group's own. */
	protected abstract String scriptRole();

	/** What a reader of this object is called in a sentence: "role", "resource group", "grant". */
	public abstract String scriptOwner();

	/** Whether the scripts are a group's own - its Try then needs the role of the session it tries. */
	public boolean scriptsOfAGroup() {
		return scriptRole().isEmpty();
	}

	/** `ALTER ROLE r` | `ALTER RESOURCE GROUP g` | `ALTER RESOURCE GROUP g FOR ROLE r`. */
	String scriptHead() {
		String group = scriptGroup();
		String role = scriptRole();
		if (group.isEmpty()) {
			return "ALTER ROLE " + AclGrammar.ident(role);
		}
		return "ALTER RESOURCE GROUP " + AclGrammar.ident(group)
		       + (role.isEmpty() ? "" : " FOR ROLE " + AclGrammar.ident(role));
	}

	private String onError(String column) {
		String value = text(column);
		return value == null ? "fail" : value;
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 40, name = "Session script",
	          description = "The SQL run as the node when a session opens (duckdb-acl spec 181)")
	public String getSessionScript() {
		return edited(SESSION_SCRIPT, text("session_script"));
	}

	public void setSessionScript(String sql) {
		edit(SESSION_SCRIPT, sql);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 41, name = "Session script on error",
	          description = "fail (the session is refused) or continue")
	public String getSessionOnError() {
		return edited(SESSION_ON_ERROR, onError("session_on_error"));
	}

	public void setSessionOnError(String value) {
		edit(SESSION_ON_ERROR, value);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 42, name = "User context script",
	          description = "The SQL run on each call in the user's context (duckdb-acl spec 212)")
	public String getCallScript() {
		return edited(CALL_SCRIPT, text("call_script"));
	}

	public void setCallScript(String sql) {
		edit(CALL_SCRIPT, sql);
	}

	@Property(viewable = true, editable = true, updatable = true, hidden = true, order = 43, name = "User context script on error",
	          description = "fail (the call is refused) or continue")
	public String getCallOnError() {
		return edited(CALL_ON_ERROR, onError("call_on_error"));
	}

	public void setCallOnError(String value) {
		edit(CALL_ON_ERROR, value);
	}

	/** Whether this reader is shown the scripts: the `policy` bundle alone - anyone else reads NULL. */
	public boolean scriptsShown() {
		return dataSource != null && dataSource.console() != null && dataSource.console().mayCall("set_session_script", null);
	}

	/** Whether this reader may try a session script (`platform.try_session_script`, the `policy` bundle's). */
	public boolean mayTry() {
		return dataSource != null && dataSource.console() != null && dataSource.console().mayCall("try_session_script", null);
	}

	/** A script property's value as the node holds it (the stale check's), or null when the id is not one. */
	protected String storedScript(String id) {
		return switch (id) {
			case SESSION_SCRIPT -> text("session_script");
			case SESSION_ON_ERROR -> text("session_on_error");
			case CALL_SCRIPT -> text("call_script");
			case CALL_ON_ERROR -> text("call_on_error");
			default -> null;
		};
	}

	/**
	 * The statements for the scripts the user changed (all set ones at Create): a script emptied is dropped (when one is
	 * stored), else set with its ON ERROR.
	 */
	protected List<String> scriptStatements(Set<String> changed) {
		List<String> out = new ArrayList<>();
		boolean all = changed == null;
		if (all || changed.contains(SESSION_SCRIPT) || changed.contains(SESSION_ON_ERROR)) {
			script(out, "SESSION SCRIPT", getSessionScript(), getSessionOnError(), !all && text("session_script") != null);
		}
		if (all || changed.contains(CALL_SCRIPT) || changed.contains(CALL_ON_ERROR)) {
			script(out, "USER CONTEXT SCRIPT", getCallScript(), getCallOnError(), !all && text("call_script") != null);
		}
		return out;
	}

	private void script(List<String> out, String kind, String sql, String onError, boolean stored) {
		if (AclGrammar.isBlank(sql)) {
			if (stored) {
				out.add(scriptHead() + " DROP " + kind);
			}
			return;
		}
		out.add(scriptHead() + " SET " + kind + " " + AclGrammar.literal(sql)
		        + ("continue".equalsIgnoreCase(onError) ? " ON ERROR CONTINUE" : ""));
	}

	/**
	 * `platform.try_session_script` with this session script in place of the stored one (duckdb-acl spec 183): what a
	 * session would run - a role's: the role's session on its own group; a grant's: the role's on the group (both named:
	 * the edited script must be one that session runs); a group's: {@code sessionRole}'s on it. Nothing is stored. Rows: pos, level, group, role, on_error, edited, ok, error_class,
	 * message, line, column.
	 */
	public List<Map<String, Object>> trySessionScript(DBRProgressMonitor monitor, String sql, String onError,
	                                                  String sessionRole) throws DBException {
		return dataSource.platformRows(monitor, trySql(sql, onError, sessionRole));
	}

	String trySql(String sql, String onError, String sessionRole) throws DBException {
		String mode = "continue".equalsIgnoreCase(onError) ? "continue" : "fail";
		String body = sql == null ? "" : sql;
		if (scriptsOfAGroup()) {
			return PlatformSql.call("try_session_script", scriptGroup(), "", body, mode,
			                        required(sessionRole, "the role of the session to try"), scriptGroup());
		}
		if (scriptGroup().isEmpty()) {
			return PlatformSql.call("try_session_script", "", scriptRole(), body, mode); // on the role's own group
		}
		// a grant's: the role's session on that group - never the role's own group, which may be another
		return PlatformSql.call("try_session_script", scriptGroup(), scriptRole(), body, mode, scriptRole(), scriptGroup());
	}

	/** One answer row of a trial as a line: `2 role analyst: ok`, `3 grant: Catalog error at 2:1 - …`, `session: served`. */
	public static String trialLine(Map<String, Object> row) {
		String level = PlatformValues.text(row.get("level"));
		Object pos = row.get("pos");
		boolean ok = Boolean.TRUE.equals(row.get("ok"));
		String message = PlatformValues.text(row.get("message"));
		if ("session".equals(level)) {
			return "session: " + (message == null ? (ok ? "served" : "refused") : message);
		}
		StringBuilder line = new StringBuilder();
		line.append(pos == null ? "" : pos + " ").append(level);
		String who = "group".equals(level) ? PlatformValues.text(row.get("group"))
		             : "role".equals(level) ? PlatformValues.text(row.get("role")) : null;
		if (who != null) {
			line.append(' ').append(who);
		}
		if (Boolean.TRUE.equals(row.get("edited"))) {
			line.append(" (edited)");
		}
		if (ok) {
			return line.append(": ok").toString();
		}
		line.append(": ");
		String errorClass = PlatformValues.text(row.get("error_class"));
		line.append(errorClass == null ? "error" : errorClass + " error");
		Object at = row.get("line");
		if (at != null) {
			line.append(" at ").append(at);
			Object column = row.get("column");
			if (column != null) {
				line.append(':').append(column);
			}
		}
		if (message != null) {
			line.append(" - ").append(message);
		}
		return line.toString();
	}
}
