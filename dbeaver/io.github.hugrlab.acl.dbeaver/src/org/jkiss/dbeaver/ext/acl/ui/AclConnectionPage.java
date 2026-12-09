package org.jkiss.dbeaver.ext.acl.ui;

import io.github.hugrlab.acl.jdbc.AclSignIns;
import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionListener;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.jkiss.code.NotNull;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.ext.acl.model.SignInChoice;
import org.jkiss.dbeaver.ext.acl.model.SignInMode;
import org.jkiss.dbeaver.ext.generic.views.GenericConnectionPage;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.ui.UIUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * The connection's Main page: Generic's, plus the one TLS choice a dev node needs on it (spec 003 addendum) - trust the
 * node's certificate without checking it. Kept as a provider property that the data source passes to the driver as
 * {@code disableCertificateVerification}, so the Driver properties tab never overwrites it (a value set there wins).
 * And the identity provider of a browser or device sign-in (spec 014): picked from what the node offers, kept as
 * provider properties too, passed as the driver's {@code issuer} / {@code client} (a value set on the Driver
 * properties tab wins).
 */
public class AclConnectionPage extends GenericConnectionPage {
	/** SWTBot's widget key (its default), so the UI tests find the picker and its button whatever DBeaver's label. */
	public static final String WIDGET_KEY = "org.eclipse.swtbot.widget.key";
	public static final String MODE_ID = "acl.signIn.mode";
	public static final String PICKER_ID = "acl.signIn.picker";
	public static final String ASK_ID = "acl.signIn.ask";

	private Button trustCertificate;
	private Combo mode;
	private Combo signIn;
	/** What the node answered when asked, all flows (null: not asked): the picker shows the mode's part of it. */
	private List<AclSignIns.Issuer> offered;
	private Button askTheNode;
	/** The picker's entries after its first (the node's default). */
	private final List<SignInChoice> choices = new ArrayList<>();

	@Override
	public void createAdvancedSettingsGroup(Composite composite) {
		Composite group = UIUtils.createTitledComposite(composite, "TLS", 1, GridData.FILL_HORIZONTAL);
		trustCertificate = UIUtils.createCheckbox(group, "Trust the node's certificate without checking it",
		    "A self-signed development node only: a node in production has a certificate your machine trusts (or name "
		        + "its CA with the driver property tlsRootCerts)",
		    false, 1);
		trustCertificate.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

		Composite signInGroup = UIUtils.createTitledComposite(composite, "Sign-in", 3, GridData.FILL_HORIZONTAL);
		mode = UIUtils.createLabelCombo(signInGroup, "Sign in", SWT.DROP_DOWN | SWT.READ_ONLY);
		GridData modeData = new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1);
		modeData.widthHint = 260;
		mode.setLayoutData(modeData);
		mode.setData(WIDGET_KEY, MODE_ID);
		for (SignInMode each : SignInMode.values()) {
			mode.add(each.label);
		}
		mode.select(0);
		mode.addSelectionListener(SelectionListener.widgetSelectedAdapter(e -> {
			refreshPicker(selectedChoice());
			site.updateButtons();
		}));
		signIn = UIUtils.createLabelCombo(signInGroup, "Identity provider", SWT.DROP_DOWN | SWT.READ_ONLY);
		// a width of its own: a long issuer URL must not push the button off the page
		GridData pickerData = new GridData(SWT.FILL, SWT.CENTER, true, false);
		pickerData.widthHint = 260;
		signIn.setLayoutData(pickerData);
		signIn.setData(WIDGET_KEY, PICKER_ID);
		signIn.setToolTipText("The identity provider and client of a sign-in in the browser or with a device code. "
		                      + "Ask the node to list what it offers");
		signIn.addSelectionListener(SelectionListener.widgetSelectedAdapter(e -> site.updateButtons()));
		askTheNode = UIUtils.createPushButton(signInGroup, "Ask the node", null);
		askTheNode.setData(WIDGET_KEY, ASK_ID);
		askTheNode.addSelectionListener(SelectionListener.widgetSelectedAdapter(e -> askTheNode()));
		// wrapped to the page's width, never widening it
		Label hint = new Label(signInGroup, SWT.WRAP);
		hint.setText("A user of the node is judged by the node alone: the password never reaches an identity provider. "
		             + "An identity provider's account is judged by the provider picked here (the node runs its password "
		             + "sign-in). Automatic: with a user name and password the node tries its own users first, then an "
		             + "identity provider's; without them you sign in in the browser.");
		GridData hintData = new GridData(SWT.FILL, SWT.TOP, true, false, 3, 1);
		hintData.widthHint = 300;
		hint.setLayoutData(hintData);
		refreshPicker(null);
	}

	/**
	 * The door to ask: the page's host and port when both are set (DBeaver fills the URL from its template even with
	 * the port empty), else a URL written whole, else none.
	 */
	static String nodeUrl(DBPConnectionConfiguration configuration) {
		String host = configuration.getHostName();
		String port = configuration.getHostPort();
		if (host != null && !host.isBlank() && port != null && !port.isBlank()) {
			return "jdbc:acl://" + host.trim() + ":" + port.trim();
		}
		String url = configuration.getUrl();
		if (url != null && url.matches("jdbc:acl://[^/:?]+:\\d+.*")) {
			return url;
		}
		return null;
	}

	/** The picker: the node's default first, then {@link #choices}, {@code selected} selected (null: the default). */
	private void fill(SignInChoice selected) {
		signIn.removeAll();
		signIn.add(SignInChoice.NODE_DEFAULT);
		int index = 0;
		for (int i = 0; i < choices.size(); i++) {
			signIn.add(choices.get(i).label());
			if (choices.get(i).sameAs(selected)) {
				index = i + 1;
			}
		}
		signIn.select(index);
	}

	private SignInMode selectedMode() {
		int index = mode == null ? -1 : mode.getSelectionIndex();
		return index >= 0 ? SignInMode.values()[index] : SignInMode.AUTO;
	}

	/**
	 * The picker for the selected mode: what the node offered for it (once asked), and {@code keep} beside them - what
	 * the connection chose stays its choice, offered or not. A mode with no provider to pick leaves it empty and off.
	 */
	private void refreshPicker(SignInChoice keep) {
		SignInMode current = selectedMode();
		choices.clear();
		if (offered != null && current.picksProvider()) {
			choices.addAll(SignInChoice.offered(offered, current.flows));
		}
		if (keep != null && current.picksProvider() && choices.stream().noneMatch(keep::sameAs)) {
			choices.add(keep);
		}
		fill(current.picksProvider() ? keep : null);
		signIn.setEnabled(current.picksProvider());
		askTheNode.setEnabled(current.picksProvider());
	}

	private SignInChoice selectedChoice() {
		int index = signIn.getSelectionIndex();
		return index > 0 && index <= choices.size() ? choices.get(index - 1) : null;
	}

	/**
	 * Asks the node's door what it offers, off the UI thread. The page's host, port and TLS choice are saved into the
	 * connection being edited first - as DBeaver's own Test Connection does - and read from there.
	 */
	private void askTheNode() {
		DBPDataSourceContainer dataSource = site.getActiveDataSource();
		SignInChoice keep = selectedChoice();
		saveSettings(dataSource);
		DBPConnectionConfiguration configuration = dataSource.getConnectionConfiguration();
		String url = nodeUrl(configuration);
		if (url == null) {
			UIUtils.showMessageBox(signIn.getShell(), "Sign-in", "Set the node's host and port first", SWT.ICON_WARNING);
			return;
		}
		Properties info = new Properties();
		info.putAll(AclDataSource.internalProperties(configuration));
		configuration.getProperties().forEach(info::setProperty);
		askTheNode.setEnabled(false);
		signIn.setToolTipText("Asking the node at " + url);
		Display display = signIn.getDisplay();
		Thread worker = new Thread(() -> {
			List<AclSignIns.Issuer> found = null;
			String error = null;
			try {
				found = AclSignIns.discover(url, info);
			} catch (Exception e) {
				error = e.getMessage();
			}
			List<AclSignIns.Issuer> answer = found;
			String refusal = error;
			display.asyncExec(() -> {
				if (signIn.isDisposed()) {
					return;
				}
				askTheNode.setEnabled(true);
				if (answer == null) {
					signIn.setToolTipText("The node did not answer: " + refusal);
					UIUtils.showMessageBox(signIn.getShell(), "Sign-in", "The node did not answer: " + refusal,
					    SWT.ICON_WARNING);
					return;
				}
				offered = answer;
				refreshPicker(keep);
				site.updateButtons();
				signIn.setToolTipText(choices.isEmpty() ? "The node offers no identity provider for this sign-in"
				                                        : "What the node offers for this sign-in");
			});
		}, "acl: ask the node for its sign-ins");
		worker.setDaemon(true);
		worker.start();
	}

	@Override
	public void loadSettings() {
		try {
			super.loadSettings();
		} finally {
			loadOwnSettings();
		}
	}

	/** The TLS box and the picker, from the connection - whatever Generic's part of the page made of it. */
	private void loadOwnSettings() {
		if (trustCertificate != null) {
			DBPConnectionConfiguration configuration = site.getActiveDataSource().getConnectionConfiguration();
			trustCertificate.setSelection(AclDataSource.trustsCertificate(configuration));
		}
		if (signIn != null) {
			DBPConnectionConfiguration configuration = site.getActiveDataSource().getConnectionConfiguration();
			SignInChoice saved = SignInChoice.saved(configuration.getProviderProperty(AclDataSource.PROP_SIGN_IN_ISSUER),
			    configuration.getProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT));
			mode.select(SignInMode.of(configuration.getProviderProperty(AclDataSource.PROP_SIGN_IN_MODE)).ordinal());
			offered = null;
			refreshPicker(saved);
		}
	}

	@Override
	public void saveSettings(@NotNull DBPDataSourceContainer dataSource) {
		super.saveSettings(dataSource);
		if (trustCertificate != null) {
			DBPConnectionConfiguration configuration = dataSource.getConnectionConfiguration();
			if (trustCertificate.getSelection()) {
				configuration.setProviderProperty(AclDataSource.PROP_TRUST_CERTIFICATE, "true");
			} else {
				configuration.removeProviderProperty(AclDataSource.PROP_TRUST_CERTIFICATE);
			}
		}
		if (signIn != null) {
			DBPConnectionConfiguration configuration = dataSource.getConnectionConfiguration();
			SignInMode current = selectedMode();
			if (current.key() == null) {
				configuration.removeProviderProperty(AclDataSource.PROP_SIGN_IN_MODE);
			} else {
				configuration.setProviderProperty(AclDataSource.PROP_SIGN_IN_MODE, current.key());
			}
			SignInChoice choice = current.picksProvider() ? selectedChoice() : null;
			if (choice == null) {
				configuration.removeProviderProperty(AclDataSource.PROP_SIGN_IN_ISSUER);
				configuration.removeProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT);
			} else {
				configuration.setProviderProperty(AclDataSource.PROP_SIGN_IN_ISSUER, choice.issuer());
				if (choice.client() == null) {
					configuration.removeProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT);
				} else {
					configuration.setProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT, choice.client());
				}
			}
		}
	}
}
