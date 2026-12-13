# Spec 016: scripts and a source's cache reset in the plugin

- **Status**: implemented
- **Date**: 2026-12-13
- **Author**: the owner's order (2026-12-13: after duckdb-acl 215, the same support in the plugin as the console's -
  hugr-platform spec 025), Claude
- **Builds on**: duckdb-acl specs 181 / 183 (session scripts, trying one), 212 (user context scripts), 214 / 215 / 218
  (a source's cache reset scripts, `platform.source_cache_resets`, `ALTER SOURCE` / `REFRESH SOURCE`); plugin specs 007,
  008 (editors: the preview is management SQL), 010 (answers)

## Problem

The plugin shows roles, resource groups and their grants, and the node's sources, but none of the scripts the node runs
for them:

- a role's, a group's and a grant's (role x group) **session script** and **user context script**, with their ON
  ERROR - `platform.roles` / `resource_groups` / `role_resource_groups` carry `session_script`, `session_on_error`,
  `call_script`, `call_on_error` (NULL to a reader without the `policy` bundle); nothing reads them;
- an attached physical catalog's **cache reset scripts** per level (`platform.source_cache_resets`: the catalog's own or
  its extension's default) - and the databases that have a binding but are not attached on this node;
- the **refresh** of a source (its cache reset on every node) after a change outside acl.

## Design

### Scripts on roles, groups and grants

- **Model**: `AclRole`, `AclResourceGroup`, `AclRoleGroup` read the four columns their rows already carry (`SELECT *`);
  getters `getSessionScript` / `getSessionOnError` / `getCallScript` / `getCallOnError`.
- **Statements** (client-side, `AclGrammar.literal` for the script - spec 011's rule for a person's text):
  - role: `ALTER ROLE <r> SET SESSION SCRIPT '<sql>' [ON ERROR CONTINUE]` / `DROP SESSION SCRIPT`, and `SET USER
    CONTEXT SCRIPT '<sql>' [ON ERROR CONTINUE]` / `DROP USER CONTEXT SCRIPT`;
  - group: `ALTER RESOURCE GROUP <g> …` the same;
  - grant: `ALTER RESOURCE GROUP <g> FOR ROLE <r> …` the same - `AclRoleGroup` becomes editable for its scripts only.
  `FAIL SESSION` / `FAIL CALL` is the default and not written.
- **Rights**: the functions `set_session_script` / `drop_session_script` (`ConsoleInfo.mayCall`); the scripts are the
  `policy` bundle's alone, so a reader without it sees "scripts are shown to the policy bundle only" rather than an
  empty script.
- **UI**: a **Scripts** tab (a `databaseEditor` folder page, as spec 008's policy pages) on the role, the group and the
  grant: a session script and a user context script, each a text area with its ON ERROR choice, saved through the
  object's manager (preview, Persist, answer - spec 010). **Try** runs `platform.try_session_script` for the edited
  session script and shows a line per layer (`2 role analyst (edited): ok`, `3 grant: Catalog error at 2:1 - …`,
  `session: served`) - nothing is stored. A role's runs the role's session on its own group; a grant's names both
  (`session_role` = the role, `session_group` = the group - the role's own group may be another); a group's asks for
  the role of the session. An empty script is not sent (the node refuses it; emptied, it is a drop on Save).

### A source's cache reset and its refresh

- **Model**: the Sources folder lists the attached sources as before (`platform.attached.<alias>`) and, where the node
  shows `platform.source_cache_resets`, joins its rows (one per database and level, `AclSource.byDatabase`) by the
  name's ASCII fold: an attached source gets its levels, a database bound but not attached here is added (`Attached
  here` false, no exposures, no refresh). Each source carries its three levels: the script that runs, and whether it
  is its own (`set`) or the extension's (`default`). A node without the view lists the sources as before, read-only.
  Its own row is read again from the view (`selfRow`: a class built from several rows of its view makes its one row).
- **Statements**: `ALTER SOURCE <db> SET CACHE RESET TABLE | SCHEMA | SOURCE '<sql>'` per changed level (`''` =
  nothing at that level) and `ALTER SOURCE <db> DROP CACHE RESET <level>` for "use the default" - one statement a level
  (duckdb-acl spec 218).
- **UI**: a **Cache reset** tab on a source: the three levels, each a text area with "own / default", editable by the
  `policy` bundle (`set_source_cache_reset` / `drop_source_cache_reset`).
- **Refresh**: an operation (`Operable`, kind `refresh_source`, **Refresh the source…**) on an attached source: the
  whole source, a schema (`<schema>`) or a table (`<schema>.<table>`) - `REFRESH SOURCE <db>[.<schema>[.<table>]]`,
  the `cluster` bundle's or passthrough (`refresh_source`), through the statement dialog (spec 008). It changes nothing
  the tree shows, so the tree is not read again after it (`Operable.operationChangesTree`).
- The view is the answering node's: the plugin's connection is to one node, so it shows that node's attachments.

## Tests

- **Unit** (`EditStatementsTest`): each script change's statements for a role, a group and a grant (set with and
  without CONTINUE, drop, both kinds); a source's levels (set, `''`, drop); the refresh operation's alternatives.
- **Live model** (`LiveEditTest`, a dev node at duckdb-acl main with 215 and 218): set and drop each kind on a role, a
  group and a grant and read the rows back; a source's level set and dropped; the refresh answered.
- **UI** (`LiveConsoleTest.aRolesScriptsTab`): the Scripts tab on a role - Try on an empty script answered without the
  node, a script typed and tried (`session: served`), Save previewing `ALTER ROLE … SET SESSION SCRIPT`.
- Run 2026-12-13 against duckdb-acl 218 (dev/node.sh on :32801, ACL_METADATA=1): every live test passed but the four
  of `ops1`, which need a hugr-node node (`ACL_CLUSTER=1`: the cluster bundle left duckdb-acl, its spec 127).

## Alternatives considered

- **`platform.*` calls in the preview** for the cache reset and the refresh: against spec 008's rule; duckdb-acl spec
  218 added the grammar (the owner's choice).
- **Scripts as plain properties** in the property sheet: a multi-line script and a Try belong to a tab.
