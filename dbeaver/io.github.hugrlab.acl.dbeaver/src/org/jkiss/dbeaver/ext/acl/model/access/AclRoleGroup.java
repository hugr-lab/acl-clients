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
 * A role's resource group (platform.role_resource_groups). Written (spec 008.2): `GRANT RESOURCE GROUP g TO ROLE r`,
 * `REVOKE RESOURCE GROUP g FROM ROLE r`; the grant itself is its key (no edit), its session and user context scripts
 * are edited (spec 016: `ALTER RESOURCE GROUP g FOR ROLE r …`, {@link AclScriptedObject}).
 */
public class AclRoleGroup extends AclScriptedObject {
	public AclRoleGroup(AclDataSource dataSource, DBSObject parent, Map<String, Object> row) {
		super(dataSource, parent, row);
	}

	@Override
	protected String nameKey() {
		return "group";
	}

	@Override
	@Property(viewable = true, editable = true, order = 1, description = "The resource group")
	public String getName() {
		return super.getName();
	}

	private String role() {
		String role = text("role");
		return role == null && getParentObject() instanceof AclRole parent ? parent.getName() : role;
	}

	@Override
	protected String scriptGroup() {
		return getName();
	}

	@Override
	protected String scriptRole() {
		String role = role();
		return role == null ? "" : role;
	}

	@Override
	public String scriptOwner() {
		return "grant";
	}

	@Override
	public boolean isEditable() {
		return true;
	}

	@Override
	public Set<String> functionsFor(Action action) {
		return switch (action) {
			case CREATE -> Set.of("grant_resource_group");
			case EDIT -> SCRIPT_FUNCTIONS;
			case DELETE -> Set.of("revoke_resource_group");
		};
	}

	@Override
	protected String selfSql() {
		return PlatformSql.view("role_resource_groups", "group", getName(), "role", scriptRole());
	}

	@Override
	protected String stored(DBRProgressMonitor monitor, String id) {
		return storedScript(id);
	}

	@Override
	public List<String> createStatements() throws DBException {
		List<String> out = new ArrayList<>();
		out.add("GRANT RESOURCE GROUP " + AclGrammar.ident(getName()) + " TO ROLE " + AclGrammar.ident(role()));
		out.addAll(scriptStatements(null));
		return out;
	}

	@Override
	public List<String> alterStatements(DBRProgressMonitor monitor, Set<String> changed) {
		return scriptStatements(changed);
	}

	@Override
	public List<String> dropStatements() {
		return List.of("REVOKE RESOURCE GROUP " + AclGrammar.ident(getName()) + " FROM ROLE " + AclGrammar.ident(role()));
	}
}
