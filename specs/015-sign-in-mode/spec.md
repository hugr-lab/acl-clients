# Spec 015: the sign-in mode - a user of the node, or an identity provider's account

- **Status**: implemented
- **Date**: 2026-12-09
- **Author**: the owner, reviewing the plugin on 2026-12-09: "and where is the sign-in mode for a native user?" Of the
  choices offered, "an explicit mode, with the node judging only the account named". Also: "check how it works in the
  cluster - DBeaver's connection goes through the orchestrator".
- **Builds on**: spec 014 (a password signs in at the node; the IdP picker), duckdb-acl spec 206 (the headers that name
  the account).

## Problem

After spec 014 a user name and password are the node's to judge, in one order: its own user first, then an IdP's
account. A person cannot say which account they mean. A typo in a node user's login sends the password to the IdP. A
node with two password clients refuses every password sign-in. And nothing on the Main page says which kind of user
the fields are for.

## Design

- **Driver**: `account` = `auto` (the default: the node decides) | `native` | `idp`. `FlightDoorSignIn` sends
  duckdb-acl spec 206's headers on the Handshake: `x-acl-sign-in`, plus for `idp` the connection's `issuer` / `client`
  as `x-acl-issuer` / `x-acl-client`. The cached bearer's key carries the account (and an `idp`'s issuer / client), so
  one login's native and IdP sign-ins never share a bearer. An older node ignores the headers: the same as `auto`.
- **Plugin**: the Main page's Sign-in group gains **Sign in**, a `SignInMode`, kept as the provider property
  `acl.signInMode` and passed by `AclDataSource.internalProperties`:

  | mode | flow | account | picker lists |
  | --- | --- | --- | --- |
  | Automatic (no property) | - | - | authcode / device clients |
  | In the browser | authcode | - | authcode / device clients |
  | As a user of the node | password | native | - (off) |
  | With an identity provider's account | password | idp | password clients |

  **Ask the node** keeps the door's whole answer, so a change of mode re-filters the picker without asking again. A
  saved provider stays the connection's choice. A mode with no provider to pick saves none.
- **The cluster**: the platform's Flight front forwards the headers and the bearer, and dials the nodes over TLS
  (duckdb-acl spec 206). A native user's ticket verifies on any node of the cluster. A live check through a deployed
  front is the follow-up: it needs a platform image with acl at spec 206.

## Tests

- Driver:
  - `FlightDoorSignInTest`: what each account sends (`auto` nothing; `native` never an issuer; `idp` the one chosen);
  - `TokenProviderTest`: one login, three accounts, three bearers;
  - `LiveDoorE2ETest.theNamedAccountIsJudgedByItsOwnSide`, against a node at spec 206 (skipped on an older one): a
    native user signs in as `native` and is the IdP's refusal as `idp`, and the IdP's analyst2 the reverse.
- Plugin:
  - `SignInModeTest`: each mode's flow and account; the IdP picker per mode;
  - `LiveSignInTest.aNodesOwnUserIsAModeOfItsOwn`: picked in the dialog, the mode turns the picker off, reaches the
    driver as account=native, and the node's own user connects.
  - The whole UI suite passes against the stand's cluster node (39/39). Against a standalone node at spec 206 the
    sign-in tests pass; the cluster bundle's tests need a cluster node.
