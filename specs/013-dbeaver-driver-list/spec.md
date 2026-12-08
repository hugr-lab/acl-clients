# Spec 013: Hugr Platform in DBeaver's own list of databases

- **Status**: implemented (the plugin's side); DBeaver's entry is a PR to dbeaver/dbeaver, the owner's
- **Date**: 2026-12-08
- **Author**: the owner (2026-12-08): "and how to add it so that the tree is not the generic one but our plugin's?"
- **Builds on**: spec 012 (the update site), the driver on Maven Central (`io.github.hugr-lab:acl-jdbc`)

## Problem

DBeaver's New Connection dialog lists only the databases DBeaver's own plugins define. A Hugr Platform node shows up
there only once a user has found and installed our plugin.

## Design

- **DBeaver's entry**: a generic driver `hugr_platform` in `org.jkiss.dbeaver.ext.generic` (a PR to dbeaver/dbeaver):
  the label Hugr Platform, our icon, `jdbc:acl://{host}:{port}` on the platform's Flight port 32010, the class
  `io.github.hugrlab.acl.jdbc.AclDriver`, the library `maven:/io.github.hugr-lab:acl-jdbc:all:RELEASE[0.1.0]` (the
  shaded jar - DBeaver downloads it). Sign-in works there, since it is the driver's; the tree is the generic one,
  and the description names the plugin's update site.
- **The plugin replaces it**: our driver declares `<replace provider="generic" driver="hugr_platform"/>` - DBeaver's
  own mechanism (ClickHouse, Databricks, Athena replace their former generic entries the same way): with the plugin
  installed the entry is the plugin's driver, and a connection made with the generic entry opens with the plugin's
  provider (the node's tree, Access control, view-as).
- The plugin's connection type and driver are labelled Hugr Platform (spec 012's name); its default port is the
  platform's 32010 (it was the dev node's 32800). The ids (`duckdb_acl`, `duckdb_acl_jdbc`) stay.

## Tests

- `PluginLoadedTest.theDriverReplacesDbeaversGenericEntry`: the declaration always; where DBeaver has the generic
  entry, that the entry's `getReplacedBy()` is our driver. Run once against a DBeaver 26.2.2 copy whose generic
  plugin carries the PR's entry (`DBEAVER_VERSION=<copy> dbeaver/build.sh`): the entry was replaced. On a DBeaver
  release with the entry it runs in CI as it is.

## Alternatives

- **The plugin itself in DBeaver** (`plugins/org.jkiss.dbeaver.ext.acl`): our tree out of the box, but every change of
  the plugin - which follows the node - becomes a DBeaver PR on DBeaver's schedule. Later, once the plugin settles.
