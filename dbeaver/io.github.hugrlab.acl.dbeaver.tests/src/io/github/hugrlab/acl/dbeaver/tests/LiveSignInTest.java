package io.github.hugrlab.acl.dbeaver.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.eclipse.swt.widgets.Display;
import org.eclipse.swtbot.eclipse.finder.SWTWorkbenchBot;
import org.eclipse.swtbot.swt.finder.junit.SWTBotJunit4ClassRunner;
import org.eclipse.swtbot.swt.finder.waits.DefaultCondition;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotCombo;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotShell;
import org.eclipse.ui.PlatformUI;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.ext.acl.ui.AclConnectionPage;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.app.DBPDataSourceRegistry;
import org.jkiss.dbeaver.model.app.DBPProject;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.connection.DBPDriver;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCResultSet;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCSession;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCStatement;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;
import org.jkiss.dbeaver.registry.DataSourceDescriptor;
import org.jkiss.dbeaver.registry.DataSourceProviderRegistry;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.jkiss.dbeaver.ui.dialogs.connection.EditConnectionDialog;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Spec 014 in a running DBeaver against dev/node.sh: a node's own user signs in with the connection's user name and
 * password, and the Main page's identity provider picker lists what the node offers - two issuers - and keeps the
 * one picked. The node's objects are made and dropped by steward1 (the policy bundle). Its connections are its own,
 * named "t014 ...", and gone after it: the console tests find theirs by name in the navigator.
 */
@RunWith(SWTBotJunit4ClassRunner.class)
public class LiveSignInTest {
	private static final VoidProgressMonitor MONITOR = new VoidProgressMonitor();
	private static final String NATIVE = "t014_native";
	private static final String ISSUER = "t014_issuer";
	private static final String CLIENT = "t014_tool";

	private static DBPDataSourceContainer steward;

	/** A connection of this test's, registered under its own name; removed again when it does not connect. */
	private static DBPDataSourceContainer connect(String name, String user, String password) throws Exception {
		DBPProject project = DBWorkbench.getPlatform().getWorkspace().getActiveProject();
		DBPDataSourceRegistry registry = project.getDataSourceRegistry();
		DBPDriver driver = DataSourceProviderRegistry.getInstance().getDataSourceProvider("duckdb_acl")
		    .getDriver("duckdb_acl_jdbc");
		DBPConnectionConfiguration configuration = new DBPConnectionConfiguration();
		configuration.setUrl(LiveTreeTest.URL);
		configuration.setUserName(user);
		configuration.setUserPassword(password);
		DataSourceDescriptor container = new DataSourceDescriptor(registry, DataSourceDescriptor.generateNewId(driver),
		    driver, configuration);
		container.setName(name);
		container.setSavePassword(true); // else DBeaver prompts for the password it was given
		registry.addDataSource(container);
		try {
			container.connect(MONITOR, true, true);
		} catch (Exception e) {
			forget(container);
			throw e;
		}
		if (!container.isConnected()) {
			forget(container);
		}
		return container;
	}

	private static synchronized AclDataSource steward() throws Exception {
		if (steward == null) {
			Workbench.waitUp();
			steward = connect("t014 steward", "steward1", "steward1-pass");
		}
		return (AclDataSource) steward.getDataSource();
	}

	private static void run(AclDataSource acl, String sql) throws Exception {
		try (JDBCSession session = DBUtils.openUtilSession(MONITOR, acl, "t014");
		     JDBCStatement statement = session.createStatement()) {
			statement.execute(sql);
		}
	}

	@AfterClass
	public static void cleanUp() throws Exception {
		if (steward != null) {
			AclDataSource acl = steward();
			run(acl, "DROP USER IF EXISTS " + NATIVE);
			run(acl, "DROP CLIENT IF EXISTS " + CLIENT);
			run(acl, "DROP ISSUER IF EXISTS " + ISSUER);
			forget(steward);
			steward = null;
		}
	}

	private static void forget(DBPDataSourceContainer container) throws Exception {
		if (container.isConnected()) {
			container.disconnect(MONITOR);
		}
		container.getRegistry().removeDataSource(container);
	}

	/** Spec 014: the connection's user name and password sign in at the node - here as one of its own users. */
	@Test
	public void aNodesOwnUserConnects() throws Exception {
		LiveTreeTest.assumeNode();
		AclDataSource acl = steward();
		run(acl, "DROP USER IF EXISTS " + NATIVE);
		run(acl, "CREATE USER " + NATIVE + " PASSWORD 'native-pass' ROLES (analyst) CLAIMS (tenant = 'globex')");
		DBPDataSourceContainer container = connect("t014 native", NATIVE, "native-pass");
		try {
			assertTrue("connected as the node's own user", container.isConnected());
			List<String> tenants = new ArrayList<>();
			try (JDBCSession session = DBUtils.openUtilSession(MONITOR, container.getDataSource(), "t014");
			     JDBCStatement statement = session.createStatement();
			     JDBCResultSet rows = statement.executeQuery("SELECT DISTINCT tenant FROM orders ORDER BY tenant")) {
				while (rows.next()) {
					tenants.add(rows.getString(1));
				}
			}
			assertEquals("its claims are its rows", List.of("globex"), tenants);
		} finally {
			forget(container);
		}
		boolean refused;
		try {
			DBPDataSourceContainer wrong = connect("t014 wrong password", NATIVE, "not-the-password");
			refused = !wrong.isConnected();
			if (!refused) {
				forget(wrong);
			}
		} catch (Exception e) {
			refused = true;
			assertTrue(String.valueOf(e.getMessage()), String.valueOf(e.getMessage()).contains("refused the sign-in"));
		}
		assertTrue("a wrong password is the node's refusal", refused);
		run(acl, "DROP USER " + NATIVE);
	}

	/** Spec 014: "Ask the node" lists every issuer and client it offers; the one picked reaches the driver. */
	@Test
	public void theIdentityProviderIsPickedFromWhatTheNodeOffers() throws Exception {
		LiveTreeTest.assumeNode();
		Workbench.waitUp();
		AclDataSource acl = steward();
		run(acl, "DROP CLIENT IF EXISTS " + CLIENT);
		run(acl, "DROP ISSUER IF EXISTS " + ISSUER);
		run(acl, "CREATE ISSUER " + ISSUER + " URL 'https://t014.example/realms/x'");
		run(acl, "CREATE CLIENT " + CLIENT + " ISSUER " + ISSUER + " AUDIENCES ('account') ROLES FROM ('roles') "
		             + "CLIENT ID 't014-tool' FLOWS (device)");
		String picked = ISSUER + " - " + CLIENT + " (device)";

		DBPProject project = DBWorkbench.getPlatform().getWorkspace().getActiveProject();
		DBPDataSourceRegistry registry = project.getDataSourceRegistry();
		DBPDriver driver = DataSourceProviderRegistry.getInstance().getDataSourceProvider("duckdb_acl")
		    .getDriver("duckdb_acl_jdbc");
		// as a person makes it: host, port and the TLS box (dev/node.sh's certificate is self-signed)
		java.net.URI door = java.net.URI.create(LiveTreeTest.URL.substring("jdbc:".length()));
		DBPConnectionConfiguration configuration = new DBPConnectionConfiguration();
		configuration.setHostName(door.getHost());
		configuration.setHostPort(String.valueOf(door.getPort()));
		configuration.setUrl("jdbc:acl://" + door.getHost() + ":" + door.getPort()); // as DBeaver saves one
		configuration.setProviderProperty(AclDataSource.PROP_TRUST_CERTIFICATE, "true");
		DataSourceDescriptor container = new DataSourceDescriptor(registry, DataSourceDescriptor.generateNewId(driver),
		    driver, configuration);
		container.setName("t014 sign-in");
		registry.addDataSource(container);
		try {
			SWTWorkbenchBot bot = new SWTWorkbenchBot();
			Display.getDefault().asyncExec(() -> EditConnectionDialog.openEditConnectionDialog(
			    PlatformUI.getWorkbench().getWorkbenchWindows()[0], container, null));
			SWTBotShell shell = shellNaming(bot, container.getName());
			try {
				pick(bot, shell, picked);
			} finally {
				if (shell.isOpen()) {
					shell.close(); // a failure leaves no dialog in front of the next test
				}
			}
			DBPConnectionConfiguration saved = container.getConnectionConfiguration();
			assertEquals(ISSUER, saved.getProviderProperty(AclDataSource.PROP_SIGN_IN_ISSUER));
			assertEquals(CLIENT, saved.getProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT));
			Map<String, String> toTheDriver = AclDataSource.internalProperties(saved);
			assertEquals("the driver gets it as issuer", ISSUER, toTheDriver.get("issuer"));
			assertEquals("... and client", CLIENT, toTheDriver.get("client"));
			assertEquals("the TLS box is kept beside it", "true", toTheDriver.get("disableCertificateVerification"));
			assertFalse("nothing written over the Driver properties tab", saved.hasProperty("issuer"));
		} finally {
			forget(container);
		}
	}

	/** In the settings dialog: ask the node, pick {@code picked}, save with OK. */
	private static void pick(SWTWorkbenchBot bot, SWTBotShell shell, String picked) {
		SWTBotCombo picker = shell.bot().comboBoxWithId(AclConnectionPage.PICKER_ID);
		assertEquals("before the node is asked: its default only", 1, picker.itemCount());
		// the page shows the connection's TLS box before the node is asked: asking saves the page first, and a box not
		// yet loaded would ask over a checked TLS a self-signed node refuses
		org.eclipse.swtbot.swt.finder.widgets.SWTBotCheckBox box = shell.bot().checkBox(LiveConnectionPageTest.LABEL);
		bot.waitUntil(new DefaultCondition() {
			@Override
			public boolean test() {
				return box.isChecked();
			}

			@Override
			public String getFailureMessage() {
				return "the TLS box does not show the connection's choice";
			}
		}, 10_000);
		shell.bot().buttonWithId(AclConnectionPage.ASK_ID).click();
		bot.waitUntil(new DefaultCondition() {
			@Override
			public boolean test() {
				return Arrays.asList(picker.items()).contains(picked);
			}

			@Override
			public String getFailureMessage() {
				return "the picker lists " + Arrays.asList(picker.items()) + ", not " + picked;
			}
		}, 30_000);
		assertTrue("the stand's own issuer is offered too: " + Arrays.asList(picker.items()),
		    picker.itemCount() >= 3);
		picker.setSelection(picked);
		assertTrue("a pick is a change: OK can save it", shell.bot().button("OK").isEnabled());
		shell.bot().button("OK").click();
		bot.waitUntil(new DefaultCondition() {
			@Override
			public boolean test() {
				return !shell.isOpen();
			}

			@Override
			public String getFailureMessage() {
				return "the settings dialog did not close";
			}
		}, 10_000);
	}

	/**
	 * Spec 015: the sign-in mode. "As a user of the node" turns the picker off and reaches the driver as account=native;
	 * a connection made so signs a node's own user in.
	 */
	@Test
	public void aNodesOwnUserIsAModeOfItsOwn() throws Exception {
		LiveTreeTest.assumeNode();
		Workbench.waitUp();
		AclDataSource acl = steward();
		run(acl, "DROP USER IF EXISTS " + NATIVE);
		run(acl, "CREATE USER " + NATIVE + " PASSWORD 'native-pass' ROLES (analyst) CLAIMS (tenant = 'globex')");
		java.net.URI door = java.net.URI.create(LiveTreeTest.URL.substring("jdbc:".length()));
		DBPProject project = DBWorkbench.getPlatform().getWorkspace().getActiveProject();
		DBPDataSourceRegistry registry = project.getDataSourceRegistry();
		DBPDriver driver = DataSourceProviderRegistry.getInstance().getDataSourceProvider("duckdb_acl")
		    .getDriver("duckdb_acl_jdbc");
		DBPConnectionConfiguration configuration = new DBPConnectionConfiguration();
		configuration.setHostName(door.getHost());
		configuration.setHostPort(String.valueOf(door.getPort()));
		configuration.setUrl("jdbc:acl://" + door.getHost() + ":" + door.getPort());
		configuration.setProviderProperty(AclDataSource.PROP_TRUST_CERTIFICATE, "true");
		configuration.setUserName(NATIVE);
		configuration.setUserPassword("native-pass");
		DataSourceDescriptor container = new DataSourceDescriptor(registry, DataSourceDescriptor.generateNewId(driver),
		    driver, configuration);
		container.setName("t014 native mode");
		container.setSavePassword(true);
		registry.addDataSource(container);
		try {
			SWTWorkbenchBot bot = new SWTWorkbenchBot();
			Display.getDefault().asyncExec(() -> EditConnectionDialog.openEditConnectionDialog(
			    PlatformUI.getWorkbench().getWorkbenchWindows()[0], container, null));
			SWTBotShell shell = shellNaming(bot, container.getName());
			try {
				SWTBotCombo mode = shell.bot().comboBoxWithId(AclConnectionPage.MODE_ID);
				mode.setSelection(org.jkiss.dbeaver.ext.acl.model.SignInMode.NATIVE.label);
				assertFalse("a user of the node picks no provider",
				    shell.bot().comboBoxWithId(AclConnectionPage.PICKER_ID).isEnabled());
				assertTrue("a mode is a change: OK can save it", shell.bot().button("OK").isEnabled());
				shell.bot().button("OK").click();
				bot.waitUntil(new DefaultCondition() {
					@Override
					public boolean test() {
						return !shell.isOpen();
					}

					@Override
					public String getFailureMessage() {
						return "the settings dialog did not close";
					}
				}, 10_000);
			} finally {
				if (shell.isOpen()) {
					shell.close();
				}
			}
			Map<String, String> toTheDriver = AclDataSource.internalProperties(container.getConnectionConfiguration());
			assertEquals("password", toTheDriver.get("flow"));
			assertEquals("native", toTheDriver.get("account"));
			assertFalse("no provider named for a user of the node", toTheDriver.containsKey("issuer"));
			container.connect(MONITOR, true, true);
			assertTrue("the node's own user signs in in its own mode", container.isConnected());
		} finally {
			forget(container);
			run(acl, "DROP USER IF EXISTS " + NATIVE);
		}
	}

	/** The connection's settings dialog: its title names the connection (DBeaver's own wording around it). */
	private static SWTBotShell shellNaming(SWTWorkbenchBot bot, String name) throws InterruptedException {
		for (int i = 0; i < 100; i++) {
			for (SWTBotShell shell : bot.shells()) {
				if (shell.getText().contains(name)) {
					return shell;
				}
			}
			Thread.sleep(100);
		}
		throw new AssertionError("no settings dialog for " + name);
	}
}
