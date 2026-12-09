package org.jkiss.dbeaver.ext.acl.ui;

import io.github.hugrlab.acl.jdbc.AclSignIns;
import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionListener;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.jkiss.code.NotNull;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.ext.acl.model.SignInChoice;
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
	private Button trustCertificate;
	private Combo signIn;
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
		signIn = UIUtils.createLabelCombo(signInGroup, "Identity provider", SWT.DROP_DOWN | SWT.READ_ONLY);
		signIn.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
		signIn.setToolTipText("The identity provider and client of a sign-in in the browser or with a device code. "
		                      + "Ask the node to list what it offers");
		askTheNode = UIUtils.createPushButton(signInGroup, "Ask the node", null);
		askTheNode.addSelectionListener(SelectionListener.widgetSelectedAdapter(e -> askTheNode()));
		Control hint = UIUtils.createInfoLabel(signInGroup,
		    "Without a user name and password you sign in in the browser, with the identity provider chosen here. "
		        + "With them you sign in at the node: as one of its own users, or with an account of an identity "
		        + "provider the node signs in for you.");
		GridData hintData = new GridData(SWT.FILL, SWT.CENTER, true, false);
		hintData.horizontalSpan = 3;
		hint.setLayoutData(hintData);
		fill(null);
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
		String url = configuration.getUrl() != null && configuration.getUrl().startsWith("jdbc:acl:")
		                 ? configuration.getUrl()
		                 : "jdbc:acl://" + configuration.getHostName() + ":" + configuration.getHostPort();
		Properties info = new Properties();
		info.putAll(AclDataSource.internalProperties(configuration));
		configuration.getProperties().forEach(info::setProperty);
		askTheNode.setEnabled(false);
		signIn.setToolTipText("Asking the node at " + configuration.getHostName() + ":" + configuration.getHostPort());
		Display display = signIn.getDisplay();
		Thread worker = new Thread(() -> {
			List<SignInChoice> found = null;
			String error = null;
			try {
				found = SignInChoice.offered(AclSignIns.discover(url, info));
			} catch (Exception e) {
				error = e.getMessage();
			}
			List<SignInChoice> answer = found;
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
				choices.clear();
				choices.addAll(answer);
				if (keep != null && answer.stream().noneMatch(keep::sameAs)) {
					choices.add(keep); // what the connection chose stays its choice, offered or not
				}
				fill(keep);
				signIn.setToolTipText(answer.isEmpty() ? "The node offers no identity provider for a browser sign-in"
				                                       : "What the node offers for a browser or device sign-in");
			});
		}, "acl: ask the node for its sign-ins");
		worker.setDaemon(true);
		worker.start();
	}

	@Override
	public void loadSettings() {
		super.loadSettings();
		if (trustCertificate != null) {
			DBPConnectionConfiguration configuration = site.getActiveDataSource().getConnectionConfiguration();
			trustCertificate.setSelection(AclDataSource.trustsCertificate(configuration));
		}
		if (signIn != null) {
			DBPConnectionConfiguration configuration = site.getActiveDataSource().getConnectionConfiguration();
			SignInChoice saved = SignInChoice.saved(configuration.getProviderProperty(AclDataSource.PROP_SIGN_IN_ISSUER),
			    configuration.getProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT));
			choices.clear();
			if (saved != null) {
				choices.add(saved);
			}
			fill(saved);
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
			SignInChoice choice = selectedChoice();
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
