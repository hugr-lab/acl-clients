package org.jkiss.dbeaver.ext.acl.ui.grant;

import java.util.HashMap;
import java.util.Map;

import org.eclipse.jface.resource.JFaceResources;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.jkiss.dbeaver.ext.acl.model.access.AclSource;

/**
 * A source's Cache reset (spec 016; duckdb-acl specs 214 / 215 / 218): per level - TABLE, SCHEMA, SOURCE - the SQL
 * every other node runs to reset the source's metadata cache after a DDL on it. "Own script" is the source's own
 * (`ALTER SOURCE s SET CACHE RESET <level> '<sql>'`, '' = nothing at that level); unticked, its extension's default runs
 * (`DROP CACHE RESET <level>` where an own one was set) and is shown read-only. Edited as the source's properties, so
 * Save previews and writes them.
 */
public class CacheResetPage extends PolicyPage {
	private static final Map<String, String> ABOUT = Map.of(
	    "TABLE", "after a DDL on one table - ${database}, ${schema}, ${table}",
	    "SCHEMA", "after a DDL on a schema itself - ${database}, ${schema}",
	    "SOURCE", "when a change cannot be narrowed - ${database}");

	private Label hint;
	private final Map<String, Button> own = new HashMap<>();
	private final Map<String, StyledText> scripts = new HashMap<>();
	private boolean filling;

	private AclSource source() {
		return (AclSource) getDatabaseObject();
	}

	private static String id(String level, String what) {
		return level.toLowerCase(java.util.Locale.ROOT) + what;
	}

	@Override
	public void createPartControl(Composite parent) {
		Composite page = new Composite(parent, SWT.NONE);
		page.setLayout(new GridLayout(1, false));
		hint = new Label(page, SWT.WRAP);
		hint.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
		for (String level : AclSource.LEVELS) {
			Group group = new Group(page, SWT.NONE);
			group.setText(level + " - " + ABOUT.get(level));
			group.setLayout(new GridLayout(1, false));
			group.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
			Button mine = new Button(group, SWT.CHECK);
			mine.setText("Own script (otherwise the extension's default)");
			StyledText text = new StyledText(group, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL);
			text.setFont(JFaceResources.getTextFont());
			text.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
			mine.addListener(SWT.Selection, e -> {
				if (!filling) {
					set(id(level, "Own"), mine.getSelection());
					text.setEditable(mine.getSelection() && editable());
				}
			});
			text.addModifyListener(e -> {
				if (!filling) {
					set(id(level, "Reset"), text.getText());
				}
			});
			own.put(level, mine);
			scripts.put(level, text);
		}
	}

	@Override
	protected void load() {
		AclSource source = source();
		boolean levels = source.hasLevels();
		boolean shown = source.scriptsShown();
		boolean can = levels && shown && editable();
		hint.setText(!levels ? "This node does not list the sources' cache reset scripts (platform.source_cache_resets)."
		             : !shown ? "The node shows the scripts to the policy bundle only - each level says whether the "
		                        + "source's own script or the default runs."
		             : (source.isAttached() ? "" : "Not attached on this node - its scripts are bound here and run on "
		                                               + "the nodes that attach it. ")
		               + "The names are substituted as literals; '' runs nothing at that level.");
		hint.getParent().layout(true, true);
		filling = true;
		for (String level : AclSource.LEVELS) {
			boolean mine = levels && source.isOwn(level);
			own.get(level).setSelection(mine);
			own.get(level).setEnabled(can);
			String sql = source.getReset(level);
			fill(scripts.get(level), shown && sql != null ? sql : "");
			scripts.get(level).setEditable(can && mine);
		}
		filling = false;
	}
}
