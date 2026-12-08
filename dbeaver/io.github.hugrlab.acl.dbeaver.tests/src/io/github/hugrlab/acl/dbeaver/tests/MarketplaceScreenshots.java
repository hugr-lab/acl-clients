package io.github.hugrlab.acl.dbeaver.tests;

import java.io.File;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swtbot.eclipse.finder.SWTWorkbenchBot;
import org.eclipse.swtbot.eclipse.finder.widgets.SWTBotEditor;
import org.eclipse.swtbot.swt.finder.finders.UIThreadRunnable;
import org.eclipse.swtbot.swt.finder.junit.SWTBotJunit4ClassRunner;
import org.eclipse.swtbot.swt.finder.waits.DefaultCondition;
import org.eclipse.swtbot.swt.finder.widgets.SWTBotTreeItem;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.jkiss.dbeaver.ext.acl.model.AclDataSource;
import org.jkiss.dbeaver.ext.acl.model.ConsoleCopy;
import org.jkiss.dbeaver.ext.acl.model.ConsoleKind;
import org.jkiss.dbeaver.ext.acl.ui.AclConsoles;
import org.jkiss.dbeaver.model.app.DBPDataSourceRegistry;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.connection.DBPDriver;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCSession;
import org.jkiss.dbeaver.model.exec.jdbc.JDBCStatement;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;
import org.jkiss.dbeaver.registry.DataSourceDescriptor;
import org.jkiss.dbeaver.registry.DataSourceProviderRegistry;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.jkiss.dbeaver.ui.editors.entity.EntityEditor;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The Eclipse Marketplace listing's pictures (dbeaver/marketplace/screenshots), taken from a running DBeaver against
 * dev/node.sh (ACL_METADATA=1) as steward1: `ACL_SCREENSHOTS=<dir> dbeaver/build.sh verify -Dtest=MarketplaceScreenshots
 * -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false`. Skipped without ACL_SCREENSHOTS. Each picture is the
 * workbench window drawn by SWT itself (Control.print), so it needs no screen focus.
 */
@RunWith(SWTBotJunit4ClassRunner.class)
public class MarketplaceScreenshots {
	private static final String NAVIGATOR = "org.jkiss.dbeaver.core.databaseNavigator";

	@Test
	public void theListingsPictures() throws Exception {
		String dir = System.getenv("ACL_SCREENSHOTS");
		// an unset variable reaches the test as the pom's text, never as a path
		Assume.assumeTrue("ACL_SCREENSHOTS names where the pictures go", dir != null && !dir.isBlank() && !dir.startsWith("$"));
		LiveTreeTest.assumeNode();
		Workbench.waitUp();
		new File(dir).mkdirs();
		DataSourceDescriptor reader = connect("analyst1", "analyst1-pass", "Hugr Platform - analyst1");
		DataSourceDescriptor node = connect("steward1", "steward1-pass", "Hugr Platform - steward1");
		run(node, "DROP VIRTUAL TABLE IF EXISTS sales.orders_2019");
		run(node, "CREATE VIRTUAL TABLE sales.orders_2019 AS memory.main.orders_2019"); // a finding for the check
		// a mask the grant editor shows with every column in view (a scrolled table prints stale header text)
		run(node, "GRANT TABLE sales.orders TO ROLE analyst WITH (select) RLS (tenant = acl_claim('tenant')) "
		              + "MASK (amount AS NULL)");
		DataSourceDescriptor viewAs = null;
		try {
			SWTWorkbenchBot bot = new SWTWorkbenchBot();
			UIThreadRunnable.syncExec(() -> {
				Shell shell = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getShell();
				shell.setMaximized(false);
				shell.setBounds(40, 40, 1440, 900);
				// the navigator alone beside the editors: DBeaver's AI chat and Files views are not the plugin's
				IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
				for (org.eclipse.ui.IViewReference view : page.getViewReferences()) {
					if (!NAVIGATOR.equals(view.getId())) {
						page.hideView(view);
					}
				}
			});
			activateNavigator();

			// 1. the catalog as a principal sees it
			SWTBotTreeItem readerTree = bot.viewById(NAVIGATOR).bot().tree().getTreeItem(reader.getName()).expand();
			expandTo(bot, readerTree, "sales", "raw", "eu");
			expandTo(bot, readerTree, "sales", "main", "Views");
			SWTBotTreeItem tables = expandTo(bot, readerTree, "sales", "main", "Tables");
			expandTo(bot, tables, "customers", "Columns");
			activateNavigator();
			tables.getNode("customers").doubleClick();
			SWTBotEditor table = waitForEditor(bot);
			IEditorPart tablePart = UIThreadRunnable.syncExec(() -> table.getReference().getEditor(true));
			table.bot().cTabItem("Data").activate(); // a page of the editor, not a folder
			bot.sleep(3_000);
			// the masked column in view, the value panel closed
			UIThreadRunnable.syncExec(() -> {
				var rows = (org.jkiss.dbeaver.ui.controls.resultset.ResultSetViewer)
				    org.jkiss.dbeaver.ui.controls.resultset.handler.ResultSetHandlerMain.getActiveResultSet(tablePart);
				rows.showPanels(false, false, false);
				if (rows.getActivePresentation() instanceof org.jkiss.dbeaver.ui.controls.resultset.spreadsheet.SpreadsheetPresentation grid) {
					rows.getModel().getVisibleAttributes().stream().filter(a -> "ssn".equals(a.getName())).findFirst()
					    .ifPresent(ssn -> {
						    grid.showAttribute(ssn);
						    grid.setCurrentAttribute(ssn);
					    });
				}
			});
			settle(bot);
			capture(dir, "01-tree.png");
			UIThreadRunnable.syncExec(() -> tablePart.getSite().getPage().closeEditor(tablePart, false));
			readerTree.collapse();
			SWTBotTreeItem connection = bot.viewById(NAVIGATOR).bot().tree().getTreeItem(node.getName()).expand();

			// 2. an administrator's Access control folder
			SWTBotTreeItem analyst = expandTo(bot, connection, "Access control", "Roles", "analyst");
			expandTo(bot, analyst, "Object grants");
			SWTBotTreeItem rights = expandTo(bot, analyst, "Effective rights", "sales");
			waitForNode(bot, rights, "customers");
			activateNavigator();
			rights.getNode("customers").select().doubleClick(); // what the role reads of it, and why
			SWTBotEditor role = waitForEditor(bot);
			bot.sleep(2_000);
			settle(bot);
			capture(dir, "02-access-control.png");
			UIThreadRunnable.syncExec(() -> {
				IEditorPart rolePart = role.getReference().getEditor(false);
				rolePart.getSite().getPage().closeEditor(rolePart, false);
			});
			rights.collapse();

			// 3. a grant's editor, its Columns tab
			SWTBotTreeItem grants = expandTo(bot, connection, "Access control", "Roles", "analyst", "Object grants");
			waitForNode(bot, grants, "sales.orders");
			activateNavigator();
			grants.getNode("sales.orders").doubleClick();
			SWTBotEditor editor = waitForEditor(bot);
			IEditorPart part = UIThreadRunnable.syncExec(() -> editor.getReference().getEditor(true));
			EntityEditor entity = (EntityEditor) part;
			UIThreadRunnable.syncExec(() -> entity.switchFolder("io.github.hugrlab.acl.grant.columns"));
			settle(bot);
			capture(dir, "03-grant-columns.png");
			UIThreadRunnable.syncExec(() -> part.getSite().getPage().closeEditor(part, false));
			expandTo(bot, connection, "Access control", "Roles").collapse();

			// 4. a virtual catalog's check
			SWTBotTreeItem check = expandTo(bot, connection, "Access control", "Virtual catalogs", "sales", "Check");
			bot.waitUntil(new DefaultCondition() {
				@Override
				public boolean test() {
					return check.getNodes().stream().anyMatch(n -> n.contains("orders_2019"));
				}

				@Override
				public String getFailureMessage() {
					return "no finding on orders_2019: " + check.getNodes();
				}
			}, 30_000);
			String finding = check.getNodes().stream().filter(n -> n.contains("orders_2019")).findFirst().orElseThrow();
			check.getNode(finding).select().contextMenu("Repair…").click();
			org.eclipse.swtbot.swt.finder.widgets.SWTBotShell repair = bot.shell("Repair");
			settle(bot);
			capture(dir, "04-check.png");
			repair.bot().button("Cancel").click();
			expandTo(bot, connection, "Access control").collapse();

			// 5. the catalog as a role sees it
			viewAs = AclConsoles.open(node, ConsoleCopy.of(ConsoleKind.VIEW_AS, node.getName(), "analyst"));
			viewAs.connect(new VoidProgressMonitor(), true, true);
			String viewName = viewAs.getName();
			activateNavigator();
			connection.collapse();
			SWTBotTreeItem viewed = bot.viewById(NAVIGATOR).bot().tree().getTreeItem(viewName).expand();
			expandTo(bot, viewed, "sales", "raw", "eu");
			expandTo(bot, viewed, "sales", "main", "Views");
			expandTo(bot, viewed, "sales", "main", "Tables", "customers", "Columns");
			viewed.select();
			settle(bot);
			capture(dir, "05-view-as.png");
		} finally {
			run(node, "DROP VIRTUAL TABLE IF EXISTS sales.orders_2019");
			run(node, "GRANT TABLE sales.orders TO ROLE analyst WITH (select) RLS (tenant = acl_claim('tenant'))");
			if (viewAs != null) {
				viewAs.disconnect(new VoidProgressMonitor());
			}
		}
	}

	private static DataSourceDescriptor connect(String user, String password, String name) throws Exception {
		DBPDataSourceRegistry registry = DBWorkbench.getPlatform().getWorkspace().getActiveProject().getDataSourceRegistry();
		DBPDriver driver = DataSourceProviderRegistry.getInstance().getDataSourceProvider("duckdb_acl")
		    .getDriver("duckdb_acl_jdbc");
		DBPConnectionConfiguration configuration = new DBPConnectionConfiguration();
		configuration.setUrl(LiveTreeTest.URL);
		configuration.setUserName(user);
		configuration.setUserPassword(password);
		DataSourceDescriptor container = new DataSourceDescriptor(registry, DataSourceDescriptor.generateNewId(driver),
		    driver, configuration);
		container.setName(name);
		container.setSavePassword(true);
		registry.addDataSource(container);
		container.connect(new VoidProgressMonitor(), true, true);
		return container;
	}

	private static void run(DataSourceDescriptor node, String sql) throws Exception {
		AclDataSource acl = (AclDataSource) node.getDataSource();
		try (JDBCSession session = DBUtils.openUtilSession(new VoidProgressMonitor(), acl, "screenshots");
		     JDBCStatement statement = session.createStatement()) {
			statement.execute(sql);
		}
	}

	/** The workbench window as SWT draws it, to a PNG. */
	private static void capture(String dir, String name) {
		UIThreadRunnable.syncExec(() -> {
			Shell shell = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getShell();
			var size = shell.getSize();
			Image image = new Image(shell.getDisplay(), size.x, size.y);
			GC gc = new GC(image);
			try {
				shell.print(gc);
			} finally {
				gc.dispose();
			}
			// an open dialog is a shell of its own: drawn where it stands over the window, framed
			for (Shell dialog : shell.getDisplay().getShells()) {
				if (dialog == shell || !dialog.isVisible() || dialog.getBounds().y > 5_000) {
					continue;
				}
				var dialogSize = dialog.getSize();
				Image picture = new Image(shell.getDisplay(), dialogSize.x, dialogSize.y);
				GC dialogGc = new GC(picture);
				try {
					dialog.print(dialogGc);
				} finally {
					dialogGc.dispose();
				}
				ImageData drawn = picture.getImageData();
				int height = 0;
				while (height < drawn.height && !blank(drawn, height)) {
					height++;
				}
				int x = dialog.getLocation().x - shell.getLocation().x;
				int y = dialog.getLocation().y - shell.getLocation().y;
				GC over = new GC(image);
				try {
					over.drawImage(picture, 0, 0, drawn.width, height, x, y, drawn.width, height);
					over.setForeground(shell.getDisplay().getSystemColor(SWT.COLOR_GRAY));
					over.drawRectangle(x - 1, y - 1, drawn.width + 1, height + 1);
				} finally {
					over.dispose();
				}
				picture.dispose();
			}
			// the title bar's and the frame's rows print white: keep the rows that hold the window's content
			ImageData data = image.getImageData();
			int top = 0;
			while (top < data.height - 1 && blank(data, top)) {
				top++;
			}
			// the content ends at the first white row (the workbench's trim, then the status line)
			int bottom = top;
			while (bottom < data.height - 1 && !blank(data, bottom + 1)) {
				bottom++;
			}
			int height = bottom - top + 1;
			Image cropped = new Image(shell.getDisplay(), data.width, height);
			GC copy = new GC(cropped);
			try {
				copy.drawImage(image, 0, top, data.width, height, 0, 0, data.width, height);
			} finally {
				copy.dispose();
			}
			ImageLoader loader = new ImageLoader();
			loader.data = new ImageData[] {cropped.getImageData()};
			loader.save(new File(dir, name).getPath(), SWT.IMAGE_PNG);
			cropped.dispose();
			image.dispose();
		});
		System.out.println("screenshot: " + new File(dir, name));
	}

	/** A row of the picture that is white across. */
	private static boolean blank(ImageData data, int y) {
		for (int x = 0; x < data.width; x += 4) {
			org.eclipse.swt.graphics.RGB rgb = data.palette.getRGB(data.getPixel(x, y));
			if (rgb.red < 245 || rgb.green < 245 || rgb.blue < 245) {
				return false;
			}
		}
		return true;
	}

	/** Lets DBeaver's background loads land before a picture. */
	private static void settle(SWTWorkbenchBot bot) {
		bot.sleep(2_500);
		UIThreadRunnable.syncExec(() -> {
			Shell shell = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getShell();
			var area = shell.getClientArea();
			shell.redraw(area.x, area.y, area.width, area.height, true); // a scrolled table leaves stale header text
			shell.update();
			while (PlatformUI.getWorkbench().getDisplay().readAndDispatch()) {
				// drain
			}
		});
	}

	private static void activateNavigator() {
		UIThreadRunnable.syncExec(() -> {
			IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
			try {
				page.activate(page.showView(NAVIGATOR));
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});
	}

	private static SWTBotEditor waitForEditor(SWTWorkbenchBot workbench) {
		workbench.waitUntil(new DefaultCondition() {
			@Override
			public boolean test() {
				return !workbench.editors().isEmpty();
			}

			@Override
			public String getFailureMessage() {
				return "no editor opened";
			}
		}, 30_000);
		return workbench.editors().get(workbench.editors().size() - 1);
	}

	private static void waitForNode(SWTWorkbenchBot bot, SWTBotTreeItem parent, String name) {
		bot.waitUntil(new DefaultCondition() {
			@Override
			public boolean test() {
				return parent.getNodes().contains(name);
			}

			@Override
			public String getFailureMessage() {
				return "no " + name + " under " + parent.getText() + ": " + parent.getNodes();
			}
		}, 30_000);
	}

	private static SWTBotTreeItem expandTo(SWTWorkbenchBot bot, SWTBotTreeItem from, String... path) {
		SWTBotTreeItem at = from;
		for (String name : path) {
			SWTBotTreeItem parent = at.expand();
			waitForNode(bot, parent, name);
			at = parent.getNode(name);
		}
		return at.expand();
	}
}
