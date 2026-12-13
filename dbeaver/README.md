# Hugr Platform for DBeaver

A DBeaver plugin (spec 007): Hugr Platform's data nodes - and a standalone duckdb-acl node, the platform's open-source
access-control core - as a connection type of its own (**Hugr Platform**), with the driver inside: nothing to download,
nothing to merge into DBeaver's config.

## Install

1. DBeaver → **Help → Install New Software…** → **Work with:** `https://hugr-lab.github.io/acl-clients/dbeaver/`
   (spec 012: the update site - DBeaver finds the plugin's updates there by itself) → select **Hugr Platform for
   DBeaver** → Next,
   accept the license.
2. DBeaver asks whether to trust the PGP key the plugin is signed with: its fingerprint is
   `AE3D 7257 F4FA 2848 A5EF  A042 56AC 9F6F 979E 19EC` (hugr-lab releases - the key the JDBC driver on Maven Central
   is signed with too). Trust it, then restart DBeaver.
   Offline, or for a release candidate: `acl-dbeaver-<version>.zip` from the
   [releases](https://github.com/hugr-lab/acl-clients/releases) (its `.sha256` beside it) - **Add… → Archive…**.
3. **New Database Connection → Hugr Platform**: host and port of the node's Flight SQL door (the template says
   32010, the platform's front - a standalone node's is its operator's choice; `dev/node.sh` serves 32800).
   - **Sign-in**: leave user and password empty for the browser sign-in (the IdP's own page; nothing is stored by
     DBeaver), or enter them to sign in at the node: as one of its own users, or with an account of an IdP the node
     signs in for you (spec 014). With "Save password" on, DBeaver keeps that password in its own credentials store -
     prefer the browser sign-in, or turn on DBeaver's secure storage.
   - **Sign in** (the Sign-in group, spec 015):
     - *Automatic*: a user name and password at the node, else the browser.
     - *In the browser*, at an identity provider.
     - *As a user of the node*: the node judges it alone, and the password never reaches an identity provider.
     - *With an identity provider's account*: user name and password, which the node signs in at the provider picked
       below.
   - **Identity provider**: for the browser sign-in, or an identity provider's account, when the node trusts several.
     **Ask the node** lists what it offers for the chosen mode. The choice reaches the driver as `issuer` /
     `client` (and the mode as `flow` / `account`); a value set on the Driver properties tab wins. The default is the
     node's first.
   - **TLS**: a node with a certificate your machine does not trust needs it in the system trust store (or its CA
     named by the driver property `tlsRootCerts`). For a self-signed development node (`dev/node.sh`), tick **Trust
     the node's certificate without checking it** under TLS on the Main page - never for a node in production.

Built against DBeaver CE 26.2.2 (Java 21).

## In DBeaver's own list

DBeaver's New Connection dialog will list **Hugr Platform** once DBeaver carries its generic entry (spec 013, a PR to
DBeaver): DBeaver downloads the driver from Maven Central, sign-in works, the tree is DBeaver's generic one. With this
plugin installed, that entry - and every connection made with it - is the plugin's own driver: the node's tree, Access
control, view-as.

## What you get

- The node's tree as the signed-in principal sees it: catalogs, schemas nested by their path (`raw` → `eu`),
  tables (columns, declared keys and references), views, table functions and scalars (parameters, result columns).
- The ACL management words highlighted in the SQL editor.
- For an administrator, **Access control ▸** on a connection (right-click in the navigator) - each item shown only when
  the node's `platform.console_info()` says it works for you (the node judges again anyway):
  - **Management console** - an SQL editor where every statement is management (`CREATE VIRTUAL …`, `GRANT …`,
    `CHECK VIRTUAL CATALOG …`): the bundles `policy`, a catalog's `manage`, any platform view.
  - **Native console** - plain SQL outside the virtual catalog (`passthrough` only). Its connection is DBeaver's
    *Production* type: red, and DBeaver confirms what it executes (in auto-commit).
  - **View as role…** - choose a role, get a read-only connection (*Test* type) whose tree is the catalog as that
    role sees it - what a user holding it gets in their own DBeaver. Metadata only: a data preview is refused
    ("a view-as session reads metadata only"). The `policy` bundle; a role that itself administers is viewed by
    `passthrough` only - the node refuses it and no connection is left. Every call of the connection says which role
    it views as, so a session the node seats again (after its idle timeout, a restart) is in the mode again - it
    never goes on as you; once you lose the right (or the role comes to hold administration) its statements are
    refused - open a new one. The catalog selector does not apply there (the role's catalog is the view).

  Each opens a connection of its own - a copy of yours (same node, same sign-in) named `<yours> · manage`,
  `· native`, `· as <role>`; it is temporary: never saved, gone when DBeaver restarts (delete it sooner as any
  connection). Asked again, the same copy is reused. A console does not run your connection's bootstrap
  statements (they would be prefixed).

- For an administrator, an **Access control** folder beside the catalogs: roles with their grants and
  **effective rights** per catalog (what the role reads of each object and why), virtual catalogs with their objects
  and the **check** (findings with the repair statement to copy), sources with their **exposures** (who reads what),
  identity (issuers, clients, role mappings), function categories, resource groups, and - for the node's operators -
  its sessions, load and doors and the cluster profile. Each part shows only what your scopes read; a part is read
  when you open it and kept - refresh the connection (F5 on it) to read the branch again.
- **Editing the policy** (roles, virtual catalogs, virtual tables and views, catalog / schema / object grants) with
  DBeaver's own actions: **Create New …** on a folder, the object's editor (double-click) for its properties, **Delete**.
  **Save** shows the statements first - the node's management grammar (`GRANT CATALOG sales TO ROLE analyst WITH
  (select) MAIN`), exactly what runs; **Open Editor** there puts them in an SQL editor to change by hand.
  - A change writes only the properties you changed, one statement each (`ALTER GRANT CATALOG … SET CAPS …`); a
    schema or object grant is written again whole (the grammar has no ALTER for it - a GRANT replaces it).
  - Capabilities are boxes: **Unstated** (the grant names none - every data capability for a catalog grant, the
    catalog grant's for a schema or object grant) or each one ticked.
  - A grant's **Row filter** and **Columns** are tabs of its editor: the predicate in an editor of its own beside the
    object's columns; the columns as a tree (a STRUCT's fields too) - each Visible, Masked (with its expression) or
    Hidden, the `COLUMNS (…)` it writes shown under it. **Check with the node** asks the node what writing the grant
    would say - the predicate binds, each column the role would read with its type - and writes nothing (a node with
    duckdb-acl spec 122).
  - Before a save, the plugin reads the object again: a property someone changed meanwhile is shown and you are asked
    whether to save over it.
  - Statements run one by one; when the node refuses one, the error lists those that ran before it (a management
    batch is not atomic, and it is not part of a transaction of yours - a ROLLBACK does not undo it).
  - What you are offered follows what the node lets you do (console_info); the node judges every statement anyway.
    A view-as connection edits nothing.
  - A virtual table's **Row filter** and **Column list** tabs: its predicate, and the source's columns - exposed or
    not, renamed, masked by an expression, NOT NULL - plus computed columns. Schemas (an alias or an expansion, with
    **Refresh from the source…**), table functions and scalars, references are edited the same way.
  - **Repair…** on a finding of Check: the node's repair - choose an alternative, fill what is in `<…>`, Execute.
  - Identity: issuers (URL, a secret by name), their clients - each clause (Audiences, Require, Roles from,
    Attributes, Flows, …) in the grammar's own syntax, read back from the node -, role mappings. Function categories
    with their members, function grants (a role or every role, grant or deny), resource groups (limits, default) and a
    role's groups; a role's administration bundles and its grants on `platform` and on sources (passthrough's). No
    field anywhere takes a key, a password or a client secret: those are the secrets service's, named.
  - **Scripts** - a tab of a role's, a resource group's and a role's group grant's editor: its session script (run as
    the node when a session opens) and its user context script (run on each call in the user's context), each with
    On error (fail or continue). Save writes `ALTER ROLE r SET SESSION SCRIPT '…'` / `ALTER RESOURCE GROUP g [FOR
    ROLE r] …`; an emptied script is dropped. **Try** runs what a session would run with the edited session script in
    its place and shows each layer's answer (a group's names the role of the session); nothing is stored. The scripts
    are the `policy` bundle's: anyone else is told the node does not show them.
  - A source's **Cache reset** tab: per level (TABLE, SCHEMA, SOURCE) the SQL every other node runs to reset the
    source's metadata cache after a DDL on it - its own (**Own script**, `ALTER SOURCE s SET CACHE RESET TABLE '…'`,
    '' = nothing) or the extension's default (shown, unticked: `DROP CACHE RESET`). The Sources folder also lists
    the databases only bound on this node (a script written for them, attached on other nodes). **Refresh the
    source…** (the `cluster` bundle's) resets a source's cache on every node after a change made outside acl:
    `REFRESH SOURCE s[.<schema>[.<table>]]`. A node with duckdb-acl specs 215 and 218.
  - The node (operate, cluster): a session's **Kill session…**, **Audit level…**, **Profile level…**; **Drain the node…**
    / **Resume the node…** on its Load row; the cluster profile's items (settings, sources, extensions - per group) on a
    cluster node, and **Add to the cluster profile…** on a drift entry (the places the node cannot know - a source's
    type and secret - left to fill).
- **View as this role** on a role of the branch: the same view-as connection, for that role.
- SQL editor templates for the main forms (`aclgrant`, `acltable`, `aclrole`, … - Ctrl+Space).

## Develop

A local JDK 21 and Maven (`brew install openjdk@21 maven`):

```sh
dbeaver/build.sh                    # the driver jar, then Tycho against DBeaver 26.2.2 (fetched once into dbeaver/.dbeaver/)
dbeaver/install-check.sh            # the p2 repository installed into a copy of that DBeaver (headless)
ACL_METADATA=1 dev/node.sh &        # (after dev/keycloak.sh: analyst1, and steward1 - the policy bundle) - then the live UI tests run too:
ACL_E2E_URL="jdbc:acl://localhost:32800?disableCertificateVerification=true" dbeaver/build.sh
```

The UI tests start that DBeaver with the plugin (SWTBot, `io.github.hugrlab.acl.dbeaver.tests`); they need a display
(CI: Xvfb) and do not take the focus. `-DskipUITests=true` skips them.

Notes:
- The target platform is the DBeaver release's own bundles (`dbeaver/target-platform/`), not DBeaver's p2 site -
  that keeps only `latest`.
- DBeaver loads a bundled driver as a whole bundle jar (`bundle:/<id>`): `io.github.hugrlab.acl.jdbc` is the
  driver's shaded jar unpacked into a bundle.
- The navigator tree is ours (`plugin.xml`), without `visibleIf`, and the model's classes live in
  `org.jkiss.dbeaver.ext.acl.model`: DBeaver evaluates `visibleIf` with JEXL limited to its own packages, so a
  condition over a class elsewhere is silently false (its editors' tabs too).
- A nested schema's name is its path (`raw.eu`, what the driver's listings filter by); the SQL DBeaver writes quotes
  each part (`sales.raw.eu.events` - `sales."raw.eu"` would be a one-part schema to the node).
