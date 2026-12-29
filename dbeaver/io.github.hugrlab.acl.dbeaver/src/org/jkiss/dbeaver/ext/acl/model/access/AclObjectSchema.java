package org.jkiss.dbeaver.ext.acl.model.access;

import java.util.List;
import java.util.Map;

import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSObject;

/**
 * A schema of a virtual catalog's objects (spec 021): what its tables, views, functions and references lie in, by the
 * `schema` column of their views - `main` for the names without one. Each list is one statement the node narrows to the
 * catalog and this schema: a catalog of thousands of objects is never read whole. Not a declared schema
 * ({@link AclVirtualSchema}: an alias or an expansion), though one may have the same path.
 */
public class AclObjectSchema extends AclPlatformObject {
	/** The schema of the objects whose names have none. */
	public static final String MAIN = "main";

	public AclObjectSchema(AclDataSource dataSource, DBSObject parent, Map<String, Object> row) {
		super(dataSource, parent, row);
	}

	@Override
	protected String nameKey() {
		return "schema";
	}

	@Override
	@Property(viewable = true, order = 1, description = "The schema's path in its catalog: raw or raw.eu")
	public String getName() {
		return super.getName();
	}

	public String catalog() {
		return catalogHeld();
	}

	@Override
	public String catalogOf() {
		return catalog();
	}

	/** What a new object's name begins with here: `raw.eu.`, nothing in main. */
	public String prefix() {
		return MAIN.equals(getName()) ? "" : getName() + ".";
	}

	private String own(String view) {
		return PlatformSql.view(view, "catalog", catalog(), "schema", getName());
	}

	@Association
	public List<AclRelation> getRelations(DBRProgressMonitor monitor) throws DBException {
		return children(monitor, "Relations", own("relations"), r -> new AclRelation(dataSource, this, r));
	}

	@Association
	public List<AclFunctionEntry> getFunctionEntries(DBRProgressMonitor monitor) throws DBException {
		return children(monitor, "FunctionEntries", own("functions"), r -> new AclFunctionEntry(dataSource, this, r));
	}

	/** The references from this schema's objects. */
	@Association
	public List<AclReferenceEntry> getReferenceEntries(DBRProgressMonitor monitor) throws DBException {
		return children(monitor, "ReferenceEntries", own("references"), r -> new AclReferenceEntry(dataSource, this, r));
	}
}
