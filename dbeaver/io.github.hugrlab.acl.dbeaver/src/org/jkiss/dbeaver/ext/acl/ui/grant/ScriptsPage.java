package org.jkiss.dbeaver.ext.acl.ui.grant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.jface.resource.JFaceResources;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.jkiss.dbeaver.ext.acl.model.access.AclScriptedObject;

/**
 * Scripts (spec 016): a role's, a resource group's or a grant's session script (duckdb-acl spec 181) and user context
 * script (spec 212), each with its ON ERROR - edited as the object's properties, so Save previews and writes them
 * (`ALTER ROLE r SET SESSION SCRIPT …`, `ALTER RESOURCE GROUP g [FOR ROLE r] …`). Try runs the edited session script
 * as a session would (`platform.try_session_script`, spec 183) and shows what each layer answered; nothing is stored.
 * The node shows the scripts to the `policy` bundle alone: anyone else is told so, never shown an empty script.
 */
public class ScriptsPage extends PolicyPage {
	private Label hint;
	private StyledText session;
	private Combo sessionOnError;
	private Button tryIt;
	private Label asRoleLabel;
	private Text asRole;
	private StyledText trial;
	private StyledText call;
	private Combo callOnError;
	private boolean filling;

	private AclScriptedObject scripted() {
		return (AclScriptedObject) getDatabaseObject();
	}

	@Override
	public void createPartControl(Composite parent) {
		Composite page = new Composite(parent, SWT.NONE);
		page.setLayout(new GridLayout(1, false));
		hint = new Label(page, SWT.WRAP);
		hint.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

		Group sessionGroup = group(page, "Session script - run as the node when a session opens");
		session = script(sessionGroup, AclScriptedObject.SESSION_SCRIPT);
		Composite sessionRow = row(sessionGroup, 5);
		sessionOnError = onError(sessionRow, AclScriptedObject.SESSION_ON_ERROR, "fail the session");
		tryIt = new Button(sessionRow, SWT.PUSH);
		tryIt.setText("Try");
		tryIt.setToolTipText("Run what a session would run with this script in place of the stored one - nothing is stored");
		asRoleLabel = new Label(sessionRow, SWT.NONE);
		asRoleLabel.setText("as a session of role");
		asRole = new Text(sessionRow, SWT.BORDER);
		asRole.setMessage("a role bound to the group");
		asRole.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
		tryIt.addListener(SWT.Selection, e -> runTrial());
		trial = new StyledText(sessionGroup, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.WRAP);
		trial.setFont(JFaceResources.getTextFont());
		GridData trialData = new GridData(SWT.FILL, SWT.FILL, true, false);
		trialData.heightHint = 70;
		trial.setLayoutData(trialData);

		Group callGroup = group(page, "User context script - run on each call in the user's context");
		call = script(callGroup, AclScriptedObject.CALL_SCRIPT);
		callOnError = onError(row(callGroup, 2), AclScriptedObject.CALL_ON_ERROR, "fail the call");
	}

	private static Group group(Composite page, String title) {
		Group group = new Group(page, SWT.NONE);
		group.setText(title);
		group.setLayout(new GridLayout(1, false));
		group.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
		return group;
	}

	private static Composite row(Composite parent, int columns) {
		Composite row = new Composite(parent, SWT.NONE);
		GridLayout layout = new GridLayout(columns, false);
		layout.marginWidth = 0;
		row.setLayout(layout);
		row.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
		return row;
	}

	private StyledText script(Composite parent, String id) {
		StyledText text = new StyledText(parent, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL);
		text.setFont(JFaceResources.getTextFont());
		text.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
		text.addModifyListener(e -> {
			if (!filling) {
				set(id, text.getText());
			}
		});
		return text;
	}

	private Combo onError(Composite row, String id, String fail) {
		Label label = new Label(row, SWT.NONE);
		label.setText("On error");
		Combo combo = new Combo(row, SWT.READ_ONLY | SWT.DROP_DOWN);
		combo.setItems(fail, "continue");
		combo.addListener(SWT.Selection, e -> {
			if (!filling) {
				set(id, combo.getSelectionIndex() == 1 ? "continue" : "fail");
			}
		});
		return combo;
	}

	private void runTrial() {
		AclScriptedObject object = scripted();
		String sql = session.getText();
		String mode = sessionOnError.getSelectionIndex() == 1 ? "continue" : "fail";
		String role = asRole.getText().trim();
		if (sql.trim().isEmpty()) {
			// the node refuses an empty trial; an emptied script is a drop - nothing a session runs to try
			trial.setText("The session script is empty - write one to try it (an empty script is dropped on Save).");
			return;
		}
		if (object.scriptsOfAGroup() && role.isEmpty()) {
			trial.setText("Name the role of the session to try: a group's script runs in the sessions of its roles.");
			return;
		}
		trial.setText("running…");
		inBackground("Try the session script", monitor -> object.trySessionScript(monitor, sql, mode, role), rows -> {
			List<String> lines = new ArrayList<>();
			for (Map<String, Object> row : rows) {
				lines.add(AclScriptedObject.trialLine(row));
			}
			trial.setText(String.join("\n", lines));
		}, failed -> trial.setText(failed == null ? "the node refused the trial" : failed));
	}

	@Override
	protected void load() {
		AclScriptedObject object = scripted();
		boolean shown = object.scriptsShown();
		boolean can = editable() && shown;
		hint.setText(shown ? "The " + object.scriptOwner() + "'s scripts run as the node (a session script when a session "
		                         + "opens, a user context script on each call in the user's context) - after the group's "
		                         + "and the role's, a grant's last. An empty script is dropped on Save."
		                   : "The node shows scripts to the policy bundle only - this connection's principal does not hold "
		                     + "it, so the " + object.scriptOwner() + "'s scripts (if any) are not shown.");
		hint.getParent().layout(true, true);
		filling = true;
		fill(session, shown ? object.getSessionScript() : "");
		fill(call, shown ? object.getCallScript() : "");
		sessionOnError.select("continue".equalsIgnoreCase(object.getSessionOnError()) ? 1 : 0);
		callOnError.select("continue".equalsIgnoreCase(object.getCallOnError()) ? 1 : 0);
		filling = false;
		session.setEditable(can);
		call.setEditable(can);
		sessionOnError.setEnabled(can);
		callOnError.setEnabled(can);
		boolean group = object.scriptsOfAGroup();
		boolean tries = shown && object.mayTry() && object.isPersisted();
		tryIt.setEnabled(tries);
		asRoleLabel.setVisible(group);
		asRole.setVisible(group);
		asRole.setEnabled(tries);
		trial.setText("");
	}
}
