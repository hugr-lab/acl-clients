# Spec 019: an ADBC driver for the platform's nodes

- **Status**: implemented - the front on the demo stand to follow
- **Date**: 2026-12-20
- **Author**: the owner, 2026-12-20, on spec 018: "an ordinary ADBC driver can be made too, so that everything that
  speaks ADBC supports it"; "impersonation is not ADBC's - there statements run the ordinary way". Claude.
- **Builds on**: duckdb-acl spec 064 (the door's `discover-auth`), spec 095 (issuers and clients, a client's flows),
  spec 192 (a node's own users, their tickets), spec 206 (the account a password sign-in names), spec 050 (a Flight
  session is a connection, kept by its cookie); our specs 003 (discovery's clients), 014 / 015 (a password signed in at
  the door, the account), 018 (the service pool - the same Go sign-in); hugr-platform spec 002 (the front).

## Problem

Anything that speaks ADBC - Python's DBAPI and pandas / polars, R, C / C++, Rust, Go, .NET, the tools built on them -
can reach a node with arrow-adbc's Flight SQL driver today, but only with a token in hand: `examples/go` and
`examples/python` show it. Nothing there does the platform's sign-in: ask the door which IdP it trusts, sign a person in
through the browser or a device code, sign a node's own user in at the door, run a service account's client
credentials, keep the bearer fresh on a long connection, and keep the session cookie the front routes by. The JDBC
driver does all of that for Java; ADBC users write it again, each in their language.

## Design

**The driver `acl`**: a Go ADBC driver that is arrow-adbc's Flight SQL driver (`driver/flightsql`) with the platform's
sign-in in front - the same Go sign-in (`aclauth`) as spec 018's pool, in the module
`github.com/hugr-lab/acl-clients/go` (package `acladbc`). Statements, results, prepared statements, bulk ingest and the catalog calls are
the Flight SQL driver's own, unchanged; the options it takes pass through.

- **Exported for every language** the way arrow-adbc ships its Go drivers: a C shared library
  (`libadbc_driver_acl.so` / `.dylib`, `adbc_driver_acl.dll`) with the entrypoint `AdbcDriverAclInit`, and a driver
  manifest `acl.toml` (ADBC's manifest format), so a driver manager loads it by the name `acl`. The export is
  arrow-adbc's own C template of the pinned release with this driver in it (`go/libadbc_driver_acl/generate.sh`, checked
  by CI): ADBC's memory and error rules are theirs to write, not ours. That module also links `aclaws` (AWS's SDK); the
  Go module a service imports does not. Built for linux amd64 /
  arm64, macOS arm64, windows amd64 and attached to the release; the Python wheel of spec 018 (`hugr-acl`) carries it
  and gives `hugr_acl.dbapi.connect(...)`. In Go it is imported as a package, no C involved.
- **The release**: `library.yml` builds and loads the library for CI and for a release alike - Linux inside
  manylinux_2_28 (it loads with any glibc from 2.28 on), macOS for 13 and later - and packs it with the licence texts of
  every Go module it links in (`licenses.sh`; a module without one fails the build). The tag `vX.Y.Z` releases all the
  clients: `release.yml` sets the Go modules' own tags (`go/vX.Y.Z`, `go/aclaws/vX.Y.Z`) on the same commit, and
  refuses a final tag that `go/aclaws/go.mod` does not name.
- **Sessions**: the cookie middleware is on (a node's session is the connection, and the front routes it by
  `acl_node`); a connection opens its session with a call that runs nothing.
- **Options** (database or connection), next to the Flight SQL driver's own:

  | option | meaning |
  | --- | --- |
  | `uri` | `grpc+tls://host:port` - the node or the front |
  | `acl.flow` | `auto` (default) - `authcode` / `device` / `password` / `client_credentials` / `workload` / `token` |
  | `acl.issuer`, `acl.client` | the IdP and its client; unset: the door's only issuer (below), and its client for the flow |
  | `acl.scope` | the OAuth scope asked of the IdP; unset: the client's, as discovery lists it |
  | `acl.account` | for `password`: `auto` / `native` / `idp` (spec 015) |
  | `username` / `password` | ADBC's own keys - for `password` |
  | `acl.secret_file`, `acl.secret_env` | where `client_credentials` reads the client secret |
  | `acl.workload.source`, `acl.workload.token_file`, `acl.workload.audience` | for `workload`: `file` / `gcp` / `azure` / `aws` (spec 018), the file, the audience asked of a metadata endpoint |
  | `acl.workload.identity` | Azure: a user-assigned identity's client id |
  | `acl.workload.use` | `bearer` (default: the node trusts the workload's issuer) or `assertion` (client credentials at the IdP with it) |
  | `acl.token` | for `token`: a bearer the caller has (it refreshes nothing) |
  | `acl.ca_file`, `adbc.flight.sql.client_option.tls_skip_verify` | the node's CA; skipping the check, for a dev node |

  `auto` = `token` if one is given, `password` if a user name is, `workload` if a workload source is,
  `client_credentials` if a secret is, else `authcode` where a browser can be opened and `device` where none can.
  Every credential is a source (a file, a variable, a metadata endpoint) read again at each sign-in, never a value
  (spec 018) - except `password`, ADBC's own key, for a person typing it.
- **The IdP: named, or the node's only one.** With `acl.issuer` unset the driver asks the door's `discover-auth`
  (unauthenticated): one issuer that can sign somebody in (spec 018's rule) - it is taken, with its OIDC endpoints from that answer and, for a person's
  flow, the one client discovery lists for that flow (spec 003). None or several (issuers, or clients for the flow):
  the connection fails, naming what the node offers; `acl.issuer` / `acl.client` choose.
- **The workload's identity** (spec 018): a JWT from a file (a Kubernetes projected token, a SPIFFE JWT-SVID, a token
  Vault / OpenBao renders), GCP's metadata server, Azure's managed identity endpoint or AWS STS - the bearer itself, or
  the client assertion of client credentials at the IdP. A tool running in a cloud signs in with no secret.
- **The flows**, as the JDBC driver runs them (`Flows`): authorization code + PKCE through a loopback redirect (RFC
  8252), the device grant (RFC 8628 - the code and the URL written to stderr), client credentials, a refresh token
  where the IdP gives one; a password is the door's to judge (the Basic handshake with `x-acl-sign-in`, spec 014 / 015)
  and answers the IdP's token or a native user's ticket.
- **Fresh on a long connection**: the bearer is renewed ahead of its `exp` (a refresh, a new client-credentials token, a
  native user signed in again - the password read again from where it came) and put on the connection's later calls.
  A person's flow that cannot renew silently (no refresh token) fails the next call with "sign in again", never opens
  a browser by itself mid-session.
- **Tokens are kept in memory only**, per driver instance, keyed by the door, the issuer, the client and who signed in
  (a password by its hash, as spec 014): another connection of the same process reuses them; nothing is written to
  disk.
- **For a service pool only** (spec 018): the connection option `acl.act_as` - the user's token for every call the
  connection makes (and its exchange, when the database is given `acl.exchange.audience`, `.client`, `.scope`,
  `.secret_file` / `.secret_env` / `.token_file`, `.subject_token_type`, `.param.<name>`), with the refusals of a
  lease acting for a user (no transaction, no session option). It is how Python's pool binds a lease; an ordinary
  connection never sets it, and the driver's documentation shows it on the pool's page, not here. (The owner,
  2026-12-20: "in ADBC we keep it as a service option" - rather than a second sign-in and exchange in Python.)

- **An error's status**: the node's refusal of a right is ADBC's `UNAUTHORIZED`, of a bearer `UNAUTHENTICATED`; a call
  a connection acting for a user does not make (a transaction, a session option) is `INVALID_STATE`; no sign-in, or no
  choice of one, fails the connection. In Go the gRPC code stays in the error's vendor code;
  over the C library a driver manager keeps the status and the text.

## Enforcement / security

- The driver decides nothing: every right is the node's. It only signs in and passes the bearer.
- A password goes only to the door the URI names, over TLS (the door refuses Basic in cleartext). A client secret is
  read from its file or variable at each use, never an option string. No token, password or secret appears in an
  error, a log line, a trace or `AdbcError` details, and none is read back by `GetOption`; a refusal is the IdP's `error` code or the node's reason.
- The IdP chosen automatically is one the node already trusts, so the choice adds no trust.

## Tests

- **Go unit**: a fake door (discover-auth with one / two issuers, a Basic handshake answering a ticket, a token
  endpoint) - the IdP taken when it is the only one, refused with the names when two; each flow; the bearer renewed
  before `exp` on a long connection; the cookie kept; no secret in any error text.
- **The C export**: the shared library loaded by the C driver manager by its manifest name; a query through it.
- **e2e** (`dev/clients-e2e.sh`), from Python's `adbc_driver_manager` (the DBAPI) and from Go:
  client credentials with the IdP chosen automatically, a workload token from a file (directly and as the assertion), a native user's password (`account=native`), a Keycloak user's
  password, the device flow driven by the test, a short-lived token renewed on an open connection; the same through the
  platform's front on the demo stand.

## Alternatives considered

- **arrow-adbc's Flight SQL driver as it is**: its OAuth options run client credentials and a token exchange, but the
  token endpoint is given by hand, there is no person's flow, no native user, no discovery; every user configures what
  the node could tell them. It stays what this driver is built on.
- **A sign-in in each language over the Flight SQL driver**: the JDBC driver's work again in Python, R, C#... - the
  reason for one Go driver every ADBC client loads.
- **A file token cache** (the JDBC driver has one, off by default): not here - tokens stay in memory.
