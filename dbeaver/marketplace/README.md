# The plugin's Eclipse Marketplace listing - Hugr Platform for DBeaver

What the listing on [marketplace.eclipse.org](https://marketplace.eclipse.org) says, field by field, and the pictures it
shows (`logo.png`, `screenshots/`). DBeaver CE has no Marketplace client: the listing is where people find the plugin;
they install it from the update site's address (spec 012).

## Before submitting

The moderators check that the update site works in Install New Software, so the listing goes in after the first final
release of acl-clients (a tag `v<major>.<minor>.<patch>` with no `-`): its `release.yml` deploys the signed p2
repository to the address below. Then: marketplace.eclipse.org → **Add Content** → **Solution**, fill the fields, upload
the logo and the screenshots, submit. A new listing is public once a moderator approves it (days).

Later releases need nothing here: each final tag replaces the update site, and the listing keeps pointing at it. Edit the
listing (its **Edit** tab) when the description or the supported DBeaver version changes.

Current for v0.1.2 (2026-12-17): the update site serves 0.1.2; DBeaver CE 26.3.0 (Eclipse 2026-12, a Java 25 runtime)
installs the release's own zip (p2's director: the request is satisfiable), and the plugin compiles against 26.3.0's
bundles with its unit tests and the UI tests that need no node passing. The build itself stays on 26.2.2: 26.3's bundles
require Java 25, and a plugin built for them would not run on 26.2's Java 21.

## Fields

| Field | Value |
| --- | --- |
| Name | Hugr Platform for DBeaver |
| Solution URL (homepage) | https://github.com/hugr-lab/acl-clients |
| Update site URL | https://hugr-lab.github.io/acl-clients/dbeaver/ |
| Feature ID | `io.github.hugrlab.acl.dbeaver.feature` |
| Documentation URL | https://hugr-lab.github.io/duckdb-acl/ (the access-control core's docs) |
| Support URL | https://github.com/hugr-lab/acl-clients/issues |
| License | MIT (open source) |
| Organization | hugr-lab |
| Categories | Database, Tools |
| Tags | hugr, dbeaver, duckdb, data platform, access control, row-level security, flight sql, jdbc |
| Platforms | Windows, macOS, Linux |
| Eclipse release | 2026-09, 2026-12 (DBeaver CE 26.2, 26.3) |
| Status | Beta (0.1.x) |

## Teaser (short description)

Hugr Platform's data nodes in DBeaver: sign in with your identity provider, browse the catalog your role sees, and
administer who reads what.

## Description

Hugr Platform serves an organization's data through governed DuckDB nodes: each person reads only what their grants
allow - rows filtered, columns masked, functions gated - whatever tool they connect with. This plugin brings the
platform's nodes into DBeaver as a connection type of their own, with the JDBC driver inside: nothing to download or
configure.

- **Sign-in** through your identity provider's own page in the browser (authorization code with PKCE), a device code, a
  password, or a token. Nothing is stored by DBeaver unless you choose it.
- **The catalog as you see it**: virtual catalogs, nested schemas, tables with their keys and references, views, table
  functions - with DuckDB's types and the objects' comments.
- **For administrators**: roles and their grants (capabilities, row filters, column tests and masks, versions) with the
  effective rights they give; virtual catalogs and their check, each finding with the repair to run; sources and who
  reads them, and a source's cache reset; issuers, clients and role mappings; function categories, resource groups,
  the scripts a role's or a group's sessions and calls run, sessions, the node's load and the cluster's profile -
  edited with DBeaver's own actions, every change shown as the statements it runs before it runs.
- **View as role**: the catalog exactly as a role sees it - what a user holding it gets in their own DBeaver.
- **Native console**: plain SQL on a node's physical databases, for the platform's passthrough administrator alone.

Works with a standalone duckdb-acl node too - the platform's open-source access-control core. Requires DBeaver CE 26.2
or later.

## Pictures

- `logo.png` - the listing's logo, 600 x 600: hugr-lab.com's icon (`static/assets/img/hugr-icon.svg`) centred on
  white, drawn by a headless browser.
- `screenshots/` - what the listing shows, in this order (1440 wide, DBeaver's dark theme on macOS):
  1. `01-tree.png` - a principal's connection: the catalog as the role sees it, and a table's data with its masked
     column (`ssn` reads `***`).
  2. `02-access-control.png` - an administrator's Access control folder: a role's grants and the effective rights it
     gets on an object (which grant decided, the caps, the columns, the masks).
  3. `03-grant-columns.png` - a grant's editor, its Columns tab: each column visible or masked, the COLUMNS it writes.
  4. `04-check.png` - a virtual catalog's check: a finding and the node's repair for it.
  5. `05-view-as.png` - a connection viewing the catalog as a role (read-only, metadata only).

The screenshots are taken by a UI test against a dev node (`dev/node.sh`), so they show what the plugin draws today -
take them again after a change the pictures show:

```sh
ACL_NODE_PORT=32801 ACL_CLUSTER=1 ACL_METADATA=1 dev/node.sh        # a dev node (keep it running)
ACL_SCREENSHOTS="$PWD/dbeaver/marketplace/screenshots" \
ACL_E2E_URL="jdbc:acl://localhost:32801?disableCertificateVerification=true" \
  dbeaver/build.sh verify -Dtest=MarketplaceScreenshots -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false
```

`MarketplaceScreenshots` (the UI tests' bundle) signs in as `analyst1` and `steward1`, adds a catalog finding and a
mask for the pictures and takes them away after, and draws the workbench window (and an open dialog) by SWT itself -
no screen capture, no focus needed. Skipped unless `ACL_SCREENSHOTS` is set.
