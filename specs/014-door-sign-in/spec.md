# Spec 014: a password signs in at the node; the plugin picks the identity provider

- **Status**: implemented
- **Date**: 2026-12-09
- **Author**: the owner, reviewing the stand on 2026-12-09:
  - "the plugin needs fixing so that a user type other than the IdP's is supported; besides, we may have several
    IdPs connected, right?"
  - "well, we also need to check the client (the plugin) in DBeaver: can one sign in with a password now, or pick
    the IdP if there are several?"
  - Answering "yes, go ahead" to removing the driver's own password grant outright (no backward compatibility
    before the release).
- **Builds on**: duckdb-acl specs 064 (the door's password sign-in) and 192 (a node's own users, their tickets).

## Problem

Checked on the stand (2026-12-09, cluster node :32800, the driver of acl-clients main):
- A Keycloak user with a password connected.
- A native user of the node (`CREATE USER`) did not: `the IdP refused the password sign-in: invalid_grant`.
- With `user` / `password` set, the driver ran the IdP's password grant itself (`Flows.password`), so the node never
  saw the credentials. The node signs in its own users only through the door: Flight's Basic handshake (duckdb-acl
  `NativeSignIn`, before spec 064's IdP path).
- The README promised "the door's password sign-in"; the code did something else.
- With several IdPs, the browser sign-in took the first issuer the door names. Another IdP could be picked only by
  typing `issuer` / `client` on the Driver properties tab, with nothing to show what the node offers.

## Design

- **A password is the node's to judge.** The driver sends `user` / `password` to the door's Handshake as Basic
  credentials (`FlightDoorSignIn`, through the `DoorSignIn` seam) and takes the bearer from the answer's
  `authorization` header. That is what Arrow's `authenticateBasicToken` does, but the driver keeps the bearer as
  text and hands it to Arrow's JDBC connection like any other token.
  - The node picks the account: a native user first, then each IdP client it lets run the password grant. No issuer
    is chosen, and discovery is not needed. `issuer` / `client` are the browser's and device's properties.
  - The bearer (a JWT, or a ticket `acl1.<payload>.<mac>`) is kept until its own `exp`, read from its second part
    (`Tokens.ofBearer`; an unreadable one is not kept). It is keyed by the door, the user and a hash of the password,
    and kept in memory only.
  - A refusal is the node's reason, never the password (SQLSTATE 28000). An unreachable door is the sign-in's error,
    and an untrusted certificate is named as one.
  - The driver's own IdP password grant (`Flows.password`) is gone. Before the release there is no switch to bring it
    back.
- **What a node offers, for a tool's picker.** `AclSignIns.discover(url, info)` is public API in the driver bundle,
  which now exports its package. It returns the door's issuers and their clients, as discovery names them.
- **The plugin's Main page** gains a **Sign-in** group:
  - an *Identity provider* picker. Its first entry is "The node's first" (no property set); then come the IdP and
    client pairs the node offers for a browser or device sign-in (`SignInChoice.offered`);
  - an **Ask the node** button, which saves the page into the connection being edited (as DBeaver's Test Connection
    does) and asks the door off the UI thread;
  - a hint on what a user name and password do.

  The choice is kept as provider properties (`acl.signInIssuer` / `acl.signInClient`), so the Driver properties tab
  never overwrites it. `AclDataSource.internalProperties` passes it to the driver as `issuer` / `client`, and a value
  set on that tab wins, as with the TLS choice. A saved choice shows as it is, and stays when the node no longer
  offers it.
- Discovery in `Driver.getPropertyInfo` (choices on the Driver properties tab) was left out: DBeaver calls it in
  several places, and a hidden network call with a timeout would stall those dialogs.

## Enforcement / security

- The password goes only to the door the connection names, over its TLS: the door refuses Basic credentials in
  cleartext (duckdb-acl spec 064).
- The IdP's client secret, if the node's password client has one, stays on the node (in its secrets service).
- Nothing derived from a password reaches disk: the bearer cache is memory only, whatever `tokenCache` says.

## Tests

- `FlightDoorSignInTest`, against Arrow's FlightServer with Basic credentials in and a bearer out:
  - the bearer comes back;
  - a refusal carries the node's reason, not the password;
  - a door that answers no bearer is named;
  - an unreachable door is not a refusal.
- `TokenProviderTest`, with a fake door:
  - the password goes to the node, and no password grant reaches the IdP;
  - no discovery or issuer is needed;
  - the bearer is kept until its `exp`;
  - a wrong password never gets the cached bearer;
  - nothing reaches the file cache;
  - an untrusted door is named for the password path too.
  The browser and device cases moved off the password.
- `LiveDoorE2ETest`, against the stand's cluster node (8/8):
  - an IdP account (analyst2) signs in at the node;
  - a wrong password is the node's refusal;
  - a native user, made and dropped by steward1, signs in and reads its tenant's rows.
- `LiveMetadataE2ETest` 11/11.
- The plugin: `SignInChoiceTest` (what the picker offers, a saved choice); the build and the unit tests (48/48). The
  UI tests run in CI under Xvfb.

## Addendum (2026-12-09): after the first merge

The owner asked to run the UI tests, and for UI tests of a native user and of two issuers. Running them found three
faults, now fixed:
- **A held bearer skipped the certificate check.** Before spec 014 every connection began with discovery at the
  door, so an untrusted certificate was named there. A bearer cached by a connection that trusted the certificate
  went straight to Arrow's connect, which says only `UNAVAILABLE: io exception`. Now:
  - the bearer's key carries the TLS it was earned over (`plain` / `unchecked` / `checked[:roots]`), so one earned
    unchecked is never handed to a checked connection;
  - `AclDriver.connect` names a certificate failure at Arrow's connect as `UntrustedDoorException` does.
  (`LiveConnectionPageTest.theBoxAloneConnectsToASelfSignedNode` caught it.)
- **The picker's layout.** A one-line hint widened the Sign-in group and pushed **Ask the node** off the page.
  - The hint now wraps, and the picker has a width of its own.
  - A pick calls `site.updateButtons()`, so OK can save it.
  - An issuer's own client, which the door names after the issuer, is labelled once.
- **Which door to ask.** DBeaver fills the URL from its template even with the port empty. `nodeUrl` takes host and
  port when both are set, else a URL written whole, else asks for them.

The page's own settings (the TLS box, the picker) load in a `finally` after Generic's. A connection saved with host
and port but no URL still opens with the TLS box unchecked. That is a DBeaver path, not seen with a connection made
in its dialog, which saves the URL.

UI tests `LiveSignInTest`, against the stand's cluster node:
- a node's own user, made by steward1, connects through DBeaver with its user name and password and reads its
  tenant's rows; a wrong password is refused;
- with a second issuer (`t014_issuer`, client `t014_tool`, `FLOWS (device)`), **Ask the node** lists it beside the
  stand's own, and the pick saved with OK reaches the driver as `issuer` / `client`.
The test's connections have names of its own (`t014 ...`), because the console tests find theirs by name in the
navigator. A failure closes the dialog it opened. The picker and its button carry SWTBot ids
(`AclConnectionPage.PICKER_ID` / `ASK_ID`). The whole UI suite passes: 38/38, unit 50/50.

## Alternatives considered

- **Keep the driver's own IdP password grant beside the node's**, for a node without a password client: rejected by
  the owner. No backward compatibility before the release, and two paths would judge one password differently.
- **A separate "node user" mode in the plugin**: not needed, since the node decides which account a name and password
  are.
