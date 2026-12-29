package org.jkiss.dbeaver.ext.acl.model.access;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jkiss.dbeaver.ext.acl.model.SchemaPath;
import org.jkiss.dbeaver.model.meta.IPropertyValueListProvider;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;

/**
 * The objects of a reference's catalog an end may name (spec 008.2): the tables, views and table functions (a To end of
 * kind function names one of the last) of the schema it is made in and of the ones its ends are typed in - never the
 * whole catalog's (spec 021). A name of another schema is typed: `raw.eu.` and the list is that schema's.
 */
public class AclObjectNames implements IPropertyValueListProvider<AclReferenceEntry> {
	@Override
	public boolean allowCustomValue() {
		return true;
	}

	/** The schemas whose objects are offered: the reference's own, then each end's. */
	static Set<String> schemas(String own, String... ends) {
		Set<String> out = new LinkedHashSet<>();
		out.add(own);
		for (String end : ends) {
			if (!AclGrammar.isBlank(end)) {
				String name = end.trim();
				String schema = name.endsWith(".") ? name.substring(0, name.length() - 1) : SchemaPath.parent(name);
				out.add(schema == null ? AclObjectSchema.MAIN : schema);
			}
		}
		return out;
	}

	@Override
	public Object[] getPossibleValues(AclReferenceEntry reference) {
		List<String> names = new ArrayList<>();
		String catalog = reference.catalog();
		if (catalog == null) {
			return names.toArray();
		}
		String own = reference.getParentObject() instanceof AclObjectSchema schema ? schema.getName() : AclObjectSchema.MAIN;
		try {
			for (Map<String, Object> row : reference.getDataSource().platformRows(new VoidProgressMonitor(),
			    PlatformSql.objectNames(catalog, schemas(own, reference.getFromObject(), reference.getToObject())))) {
				names.add(PlatformValues.text(row.get("name")));
			}
		} catch (Exception e) {
			// typed instead
		}
		return names.toArray();
	}
}
