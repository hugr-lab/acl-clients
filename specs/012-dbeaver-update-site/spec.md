# Spec 012: the DBeaver plugin's update site, signed

- **Status**: implemented
- **Date**: 2026-12-08
- **Author**: the owner (2026-12-08): "теперь нужно разобраться с публикацией dbeaver плагина"
- **Builds on**: spec 007 (the plugin and its zipped p2 repository on the release)

## Problem

The plugin reached a user only as a zip on a GitHub release (Install New Software -> Archive): no address DBeaver
updates against, nothing to list on the Eclipse Marketplace, and unsigned content DBeaver warns about.

## Design

- **The update site**: a final release (a tag with no `-`) deploys its p2 repository to GitHub Pages:
  `https://hugr-lab.github.io/acl-clients/dbeaver/`. DBeaver CE has no Marketplace client: a plugin is installed from an
  update site's address (Help -> Install New Software), and updates are found there. Only the latest release is
  served; a release candidate stays a zip on its release. A page at the address (`dbeaver/update-site.html`) says how to
  install and which key's fingerprint to check.
- **Signed**: the release's p2 repository carries p2's own PGP signatures (Eclipse 4.21+; `tycho-gpg-plugin`
  `sign-p2-artifacts` in the site's `sign` profile, then the zip archived again). The key is the release key the JDBC
  driver on Maven Central is signed with (`AE3D 7257 F4FA 2848 A5EF  A042 56AC 9F6F 979E 19EC`, repository secrets
  `GPG_PRIVATE_KEY` / `GPG_PASSPHRASE`): the job imports it into gpg and signs by its fingerprint (the plugin's `bc`
  signer still called gpg). DBeaver shows the fingerprint on install and asks to trust it; without the secrets the
  repository is built unsigned, with a warning.
- **Pages**: the repository's Pages source is "GitHub Actions" (a setting the owner turns on); the `pages` job deploys
  what the `dbeaver` job uploaded.
- **Then** (the owner's): an Eclipse Marketplace listing naming the update site, as other DBeaver plugins have; the
  driver in DBeaver's own driver list once it is on Maven Central (a PR to dbeaver/dbeaver).
- **The listing** (addendum, 2026-12-08): the plugin is **Hugr Platform for DBeaver** (the owner's name - the feature's
  label, the update site's page, the README; it works with a standalone duckdb-acl node too). What the listing says,
  field by field, and its pictures are `dbeaver/marketplace/` - the screenshots taken by a UI test
  (`MarketplaceScreenshots`, skipped unless `ACL_SCREENSHOTS` names where they go) against a dev node, so they are
  taken again, never drawn by hand.

## Tests

- Locally with a throwaway key: `dbeaver/build.sh clean verify -Psign -Dgpg.keyname=<fpr>` signs the plugin, the driver
  bundle and the feature (`pgp.signatures` on each artifact, `pgp.publicKeys` on the repository);
  `dbeaver/install-check.sh` installs the signed repository into DBeaver 26.2.2 with p2's director (an invalid
  signature would abort it).
- The release workflow runs on the first final tag (a release needs the owner's yes).
