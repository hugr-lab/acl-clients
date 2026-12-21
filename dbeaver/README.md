# Hugr Platform for DBeaver

A DBeaver plugin (spec 007): Hugr Platform's data nodes - and a standalone duckdb-acl node, the platform's open-source
access-control core - as a connection type of its own (**Hugr Platform**), with the driver inside.

How to install and use it: [the DBeaver plugin](../docs/dbeaver.md). This page is how to develop it.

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
