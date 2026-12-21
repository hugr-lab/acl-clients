# Spec 018: a service's pool - connections that act for their users (Go, Python, Java)

- **Status**: implemented; run by hand through the platform's front on its demo stand 2026-12-21 (Go, Python, Java) -
  its own check there is hugr-platform spec 031's
- **Date**: 2026-12-19 (the sign-in and the decisions: 2026-12-20)
- **Author**: the owner's ask (a pool like pgx's `pgxpool`, with an "impersonate as" option on what it hands out), Claude.
  The owner, 2026-12-20, on the draft: the names, affinity on, the asyncio pool and the order accepted; and on signing
  in - "besides naming the IdP by hand, it can be chosen automatically (if there is one)", "native users must be
  supported as the pool's owner", "external tokens will come from users, but exchanging the user's token for the
  user's token for the platform may be needed"; and "impersonation is not ADBC's - there statements run the ordinary
  way; services and the packages (Python, Go, Java) are where it is needed" (the ordinary driver is spec 019).
- **Builds on**: duckdb-acl spec 223 (`x-acl-act-as` on a pool's durable Flight session; hugr-node v0.6.6), spec 050
  (a Flight session IS a connection, kept by its cookie), spec 059 (token binding), spec 135 (a session moves between
  nodes by its state cookie), spec 064 (the door's `discover-auth`), spec 192 (a node's own users, their tickets),
  spec 206 (the account a password sign-in names); our specs 014 / 015 (a password signed in at the door) and 019 (the
  ADBC driver); hugr-platform spec 002 (the front routes by the `acl_node` cookie); tresor spec 061 (a pool's user's
  secrets). Verified on the platform's demo stand (hugr-platform #98, `check_act_as`).

## Problem

A service in front of the platform - the MCP server for agents first, a GraphQL or REST interface next - serves many
users and must not hold a node session per user: a session is a held duckdb connection, a seat under
`acl_max_sessions`, a token exchange and a delegation grant at tresor. Since duckdb-acl spec 223 a node lets ONE
session of the service's own principal run a statement as a user: each call carries the user's token as
`x-acl-act-as`, the statement is decided with the user's rights and secrets, and runs on the pool's connection in the
pool's resource group.

That contract is a header on every RPC of a statement, on a durable session, with refusals a client must not trip into
(transactions, session options, a per-call session). Every service would write the same plumbing: N sessions kept
open through the front, the pool's own sign-in kept fresh, the user's token made one the nodes accept, the header on
each call and off again, a lost session replaced. This spec gives that plumbing once, in the three languages services
are written in, with the shape Go's `pgxpool`, Python's `psycopg_pool` and Java's DataSource pools have taught
everyone: **acquire a connection from the pool, use it, release it** - with one option on the acquire: **act as** a
user.

## The model (all three languages)

- **A pool is N durable sessions of the service's principal.** Each is one Flight connection with its own cookie jar,
  so its own session on a node (spec 050); through the front each sits on the node its cookie names (`acl_node`). The
  pool opens a session with a call that runs nothing (`GetSessionOptions`), so the cookie is there before the first
  statement: the node refuses the header on a call without one.
- **Acquire leases one session exclusively** until Release - a node runs one statement at a time per session, and a
  result stream holds it. `MaxConns` bounds the sessions, `MinConns` keeps some open; an acquire waits (bounded by its
  context / timeout) when all are leased.
- **`ActAs(token)` binds the lease to a user**: every call the lease makes carries `x-acl-act-as: <token>` - the
  statement's GetFlightInfo and DoGet, a prepared statement's calls, the catalog RPCs, a bulk ingest - so whatever the
  lease reads of the catalog is the USER's. A service walks that catalog with ordinary statements, one level at a
  time (`information_schema.schemata` / `.tables` / `.columns`, `duckdb_functions()` with the catalog and schema in
  the WHERE, and a LIMIT) - never `GetObjects` of everything, which answers a whole subtree. Release takes the header off
  and closes what the lease prepared (a prepared handle is bound to the user and the session). An acquire without
  `ActAs` is the pool's own principal - for the service's own reads; its role should hold no data grants.
- **What a lease acting for a user refuses itself**, before the node does: a transaction (Begin / autocommit off /
  commit), a session option (`SetSessionOptions`; JDBC's `setCatalog` / `setSchema`, which are a `USE`), the session's
  close. The node refuses the rest - `SET`, `USE`, temp tables in SQL - and its message is passed on as it is.
- **Signing in** - the pool's own principal, and the user's token made one the nodes accept: below.
- **Affinity** (on by default): an acquire for a user prefers an idle session that last served that user (`iss` +
  `sub` of the token the node is sent - after an exchange, the exchanged one's; a native ticket's `sub` under the
  issuer `local`). The node keeps a record per (pool session, user) - a token exchange at the IdP and a delegation
  grant at tresor when it opens, `acl_max_acting_records` (256) per session; spreading one user over every session
  multiplies both. When no such session is idle, any idle one is taken: affinity never makes an acquire wait.
- **A lost session is replaced, a statement is not re-run.** A session the node no longer knows, a node that is gone
  or draining (`UNAVAILABLE`), a stream cut mid-way: the connection is discarded and the error goes to the caller (it
  knows whether its statement may run twice - pgx's rule). The next acquire opens a fresh session. A session a front
  moves keeps working (spec 135) and needs nothing from the pool.
- **Health and rotation**: an idle session is touched before the node's idle timeout would end it
  (`HealthCheckPeriod`, below `acl_session_idle_timeout`, 900 s by default, by `GetSessionOptions` - the pool's own
  call); `MaxConnLifetime` closes a session after its time (with `CloseSession`, duckdb-acl spec 050 / our spec 017)
  so that after a scale-out the pool spreads over the new nodes; `MaxConnIdleTime` closes what is above `MinConns`.
- **Errors are typed**: the pool may not act for the user (`act_as`: none of the user's roles, an administering role),
  the user's token refused (expired, unknown issuer or client), the exchange refused by the IdP, the session lost, the
  node draining, the IdP not chosen (below); anything else is the node's message, unchanged.
- **Stats**: sessions open / idle / leased, acquires and their waits, leases per user mode (own / acting), sessions
  replaced, exchanges made / served from memory - pgxpool's `Stat()`, each language's way.

## Signing in

### The IdP: named, or the node's only one

Every flow that talks to an IdP (the pool's client credentials, the user's token exchange) takes the issuer from
`issuer` when it is set, and otherwise from the node: the door's `discover-auth` (duckdb-acl spec 064 - unauthenticated,
also through the front) lists the issuers it trusts with their OIDC endpoints. A choice is an issuer that can sign
somebody in: one with a token endpoint or with clients listed. A cluster's own issuer (duckdb-acl spec 225) has neither,
so trusting it beside the platform's IdP leaves the choice alone; an issuer whose endpoints the node could not read but
that lists clients still counts, so a node with a sick IdP is ambiguous, never silently wrong. **Exactly one: it is
taken**, its token endpoint from that answer. None or several: the pool does not open, with a typed error that names the issuers
offered (names and URLs - nothing secret is in the answer); the service sets `issuer`. The node is asked once, when
the pool opens; a refresh uses the endpoint it found. `issuer` takes the door's name for the issuer or its URL, as
spec 015's `x-acl-issuer` does.

### A source, never a value

Every credential the library uses is named by **where it is read** - a file, a cloud's metadata endpoint, an
environment variable (for a developer's machine; a deployment's manifests pin nothing) - and read there again at each sign-in, never kept between them and never given as a value in a
configuration, an argument, a log, an error. Whatever rotates it - the kubelet, Vault / OpenBao's agent or its CSI
driver rendering into a file, a SPIFFE helper, the cloud - the pool picks the new one up without a restart, and the
service's manifests hold no secret.

### The pool's own principal

One of these, each refreshed ahead of its `exp` and put on each session at acquire. Under
`acl_session_token_binding='connect'` a stale bearer still runs an open session but opens no new one - and a session
opens anew whenever the front moves it, so a pool never lets its bearer go stale.

- **The workload's identity** - the way in a cloud: a JWT that proves the service's workload, managed where the
  workload runs, with no secret at all. Its sources:
  - **a file**: a Kubernetes projected service account token with the platform's audience (any namespace; the kubelet
    renews it at 80 % of its lifetime, the pool reads the file again), AKS workload identity's token file, a SPIFFE
    JWT-SVID, a token Vault / OpenBao's agent renders;
  - **GCP**: the metadata server's identity token for an `audience` (GCE, GKE, Cloud Run, Functions);
  - **Azure**: the managed identity endpoint (IMDS, or `IDENTITY_ENDPOINT` on App Service / Container Apps /
    Functions) - an Entra token for the platform's application;
  - **AWS**: STS `GetWebIdentityToken` (IAM outbound identity federation) - a JWT for the role, with our audience; it
    is SigV4-signed, so it lives in a module of its own with the AWS SDK, kept out of the core.

  The token is used one of two ways:
  - **directly**: it is the pool's bearer, and the node trusts its issuer (the cluster's, Google's, the Entra tenant,
    AWS's, Vault's) by the policy's `ISSUER` and a `CLIENT` with `AUDIENCES`, `REQUIRE sub = '…'` and `ROLES CONSTANT
    (<pool role>)` (duckdb-acl spec 095 as it is);
  - **as the client assertion** (RFC 7523, `client_assertion_type=…:jwt-bearer`) of client credentials at the
    platform's IdP - Keycloak's "signed JWT issued by an identity provider" (Kubernetes, SPIFFE, OIDC), Entra's
    federated credentials: the node then sees an ordinary IdP token, the roles kept at the IdP. The same assertion
    authenticates the users' token exchange, so the exchange needs no secret either.
- **An IdP's service account with a secret**: client credentials, the secret read from a file or the environment (a
  file Vault / OpenBao renders and rotates).
- **A native user of the node** (duckdb-acl spec 192): the door's Basic handshake with `x-acl-sign-in: native`
  (spec 206; our spec 015's `account=native`), whose answer is the user's ticket `acl1.<payload>.<mac>` - its `exp`
  read from the payload, as the JDBC driver's `Tokens.ofBearer` does (`acl_user_ticket_lifetime`, 12 h by default). The
  pool signs in again before that `exp`, reading the password again. The ticket verifies on every node of a cluster,
  so through the front too. The right to act for users is the native user's roles' (`ALTER ROLE … SET ACT FOR
  ROLES`), as for any principal.
- **The caller's own token source** (a function / an interface), for anything else.

### The user's token

The user's token is the caller's: a string, or a source the lease asks before each call (a long lease outlives a short
token). The library never verifies it (the node does) and never logs it. It reads `iss`, `sub` and `exp`, unverified,
for affinity and to refuse an expired token without a round trip. Two ways it reaches the node:

- **As it is** - the node trusts its issuer and client (the policy's `ISSUER` / `CLIENT`, duckdb-acl spec 095): a token
  the platform's IdP issued for the platform's audience, or an external IdP the policy names.
- **Exchanged** (`UserTokens: Exchange{…}`): the token the service received - for the service's own audience, as an MCP
  client sends one - is exchanged at the IdP (RFC 8693: `grant_type=urn:ietf:params:oauth:grant-type:token-exchange`,
  `subject_token` the user's, `audience` the platform's) for the user's token for the platform; the exchanged token is
  what `ActAs` sends. The exchange runs as the pool's IdP client (its workload assertion or its secret) or, when the
  pool's principal is not one (a workload token used directly, a native user), as an exchange client of its own,
  authenticated the same two ways. The subject token type and any further
  form parameters are options, so an IdP's own variant fits (Keycloak's standard token exchange is internal to
  internal; an external IdP's token is its legacy preview feature, or that IdP named in the policy instead).
  - An exchanged token is kept **in memory only**, keyed by a hash of the user's token, until shortly before the
    earlier of the two tokens' `exp`; the cache is bounded (least recently used goes). It saves the IdP an exchange
    per statement of one user's request. Nothing is written anywhere.
  - A refusal is typed with the IdP's `error` code, never a token.

## A service next to the platform

The services around the platform run in the same clouds, usually the same Kubernetes cluster, in namespaces of their
own. The aim (the owner, 2026-12-20): no credential pinned in an environment variable or anywhere else, rotation where
a secret is unavoidable (Vault / OpenBao), the service's identity managed in the cloud it runs in. The recipe the
docs give:

- **In the platform's cluster**: a service account per service in its namespace and a projected token volume with the
  platform's audience; the pool's principal is that file, used directly. The policy trusts the cluster's issuer and
  names the service: a `CLIENT` with `REQUIRE sub = 'system:serviceaccount:<namespace>:<account>'` and `ROLES
  CONSTANT (<pool role>)`, the pool role's `ACT FOR ROLES (…)`. Nothing secret in the service's manifests; nothing to
  rotate by hand. Users' tokens exchanged (if they must be) by an IdP client that authenticates with the same token.
- **In another cluster or cloud**: its public OIDC issuer (AKS, EKS and GKE publish one), or the cloud's own identity
  (an Entra managed identity, a Google service account, an AWS role) - the node trusts that issuer, or the platform's
  IdP federates it.
- **Where a secret cannot be avoided** (an IdP without federated client authentication, a native user): a file Vault /
  OpenBao renders and rotates.

Two pieces outside this repository, each a spec of its own:
- **duckdb-acl spec 225**: a cluster's own issuer (`https://kubernetes.default.svc…`) publishes its discovery document and keys
  only on the API server, to service accounts (the default `system:service-account-issuer-discovery` binding) - the
  node reads them with its own service account token and the cluster's CA, as Keycloak does. A managed cluster's
  public issuer needs nothing.
- **hugr-platform spec 031**: its cluster's issuer in the first policy, and a service registered by its namespace and account
  (the chart's values or the console) - the client and the pool role written for it.

## The libraries

One implementation of the sign-in and the act-as plumbing, in Go; the ADBC driver (spec 019) is that Go code exported,
and Python's pool sits on it. Java has its own, inside the JDBC driver, which already signs in at the door.

### Go: `github.com/hugr-lab/acl-clients/go/aclpool`

One Go module `github.com/hugr-lab/acl-clients/go` (tags `go/vX.Y.Z`): the sign-in (`aclauth`), the ADBC driver
(spec 019) and `aclpool` over them. Underneath is arrow-adbc's Flight SQL driver (`go/driver/flightsql`, a module of
its own since ADBC 25): each session is an `adbc.Connection` with the cookie middleware (one jar per connection). The
pool's bearer and `x-acl-act-as` are gRPC per-call credentials of the session's channel (`acladbc.Conn.ActAs`), not the
driver's header options: those are copied onto a statement when it is made, so a prepared statement's close or a catalog
call would miss a change; a credential is read by every call, a renewed bearer reaches an open connection, and taking
the user off takes effect at once. The driver's traces and logs show only its own headers, never these.

```go
pool, err := aclpool.New(ctx, aclpool.Config{
	URI:        "grpc+tls://hugr.example.org:32010",
	Principal:  aclpool.Workload(aclpool.TokenFile("/var/run/secrets/hugr/token")), // a projected token, used directly
	// or: aclpool.ClientCredentials("mcp", aclpool.Assertion(aclpool.TokenFile(...)))        - at the IdP (the node's only one)
	// or: aclpool.ClientCredentials("mcp", aclpool.Secret(aclpool.SecretFile("/run/secrets/mcp"))) - a file Vault renders
	// or: aclpool.NativeUser("mcp-pool", aclpool.SecretFile("/run/secrets/mcp-pool"))
	UserTokens: &aclpool.Exchange{Audience: "hugr"}, // or nothing: users' tokens go as they are
	MaxConns:   16,
})
defer pool.Close()

conn, err := pool.Acquire(ctx, aclpool.ActAs(userToken))
if err != nil {
	return err
}
defer conn.Release()
rows, err := conn.Query(ctx, "SELECT id, amount FROM sales.orders WHERE region = ?", "north") // array.RecordReader
n, err := conn.Exec(ctx, "UPDATE sales.orders SET ... WHERE id = ?", 7)
tables, err := conn.Query(ctx, "SELECT table_name FROM information_schema.tables WHERE table_catalog = ? AND table_schema = ? ORDER BY table_name LIMIT 100", "sales", "eu") // the user's catalog, one level

// one statement: acquire, run, release when the reader is released
rows, err = pool.Query(ctx, aclpool.ActAs(userToken), "SELECT count(*) FROM sales.orders")
```

- Arguments are bound as one Arrow row (nil, bool, integers, floats, string, `[]byte`, `time.Time`); anything else, and
  a bulk ingest, goes through `Conn.NewStatement`, the ADBC statement with its calls typed and closed by the lease.
- `Conn.SetSessionOption` is the pool's own lease's only (`ErrSessionState` under a user); a session so changed ends
  with the lease instead of going back.
- After a session is lost, every idle one not heard of since is touched before it is handed out: a node that went away
  took them all, and one caller has already paid for the news.
- A call whose context ends is cancelled on the node, the first row of a long computation included (duckdb-acl spec
  226), so the session is free for the next lease.

### Python: `hugr-acl` (import `hugr_acl`)

Over the ADBC driver of spec 019, which the wheel carries (one per platform, as `adbc-driver-flightsql`'s wheels carry
theirs): the sign-in and the exchange are the Go code's, not written again in Python. The pool leases DBAPI
connections opened with autocommit ON (ADBC's DBAPI default is off, which would open a transaction - refused under the
header) and binds a lease to its user with the driver's connection option `acl.act_as` (spec 019), cleared at release.
An asyncio pool for async servers (an MCP server is one) runs the driver's calls on threads; the driver releases the
GIL.

```python
from hugr_acl import AsyncPool, Pool, exchange, token_file, workload

pool = Pool("grpc+tls://hugr.example.org:32010",
            principal=workload(token_file("/var/run/secrets/hugr/token")),
            user_tokens=exchange("hugr"),
            max_size=16)
with pool.connection(act_as=user_token) as conn, conn.cursor() as cur:
    cur.execute("SELECT id, amount FROM sales.orders WHERE region = ?", ("north",))
    table = cur.fetch_arrow_table()

async with AsyncPool("grpc+tls://hugr.example.org:32010", principal=..., max_size=16) as apool:
    async with apool.connection(act_as=user_token) as conn:
        table = await conn.fetch_arrow("SELECT count(*) FROM sales.orders")
```

- A credential is an object that names where it is read (`token_file`, `secret_file`, `secret_env`, `gcp`, `azure`,
  `aws`); a string in its place is refused, so a secret cannot be passed by its value.
- `act_as` may be a callable, asked before each statement. An empty token is refused, never the pool's own lease.
- The driver manager keeps the message and the ADBC status of an error, not the call's own code, so an error is typed by
  its status, the driver's text and the code that text ends with. Each type is also the PEP 249 class ADBC raised.
- A cursor's `rowcount` after `execute` is -1 (ADBC's DBAPI asks for a result); `executemany`, and `AsyncPool`'s
  `execute`, answer the rows changed.
- A cancelled asyncio task cancels its statement; the session goes back when the statement has ended, however often the
  task is cancelled meanwhile (anyio cancels at every await).
- `hugr_acl.dbapi.connect` is the ordinary connection of spec 019, signing a person in.
- The wheel is `py3-none-<platform>` (manylinux_2_28, macOS 13, Windows), with the library and its licences. A release
  attaches the wheels and publishes them to PyPI by the organization's `PYPI_API_TOKEN`.

### Java: `AclPool` in `io.github.hugr-lab:acl-jdbc`

Over our JDBC driver, so a lease is a `java.sql.Connection` and everything JDBC (JdbcTemplate, jOOQ, MyBatis) works on
it. Arrow's Flight SQL JDBC fixes a connection's headers at connect; the act-as header goes into the call options the
connection's handler sends on every call (`ArrowFlightSqlClientHandler.options`, reached the way `FlightIngest` /
`FlightSessionEnd` reach the handler: by reflection, pinned with Arrow's version, failing by name if it moves). The
driver already signs a native user in at the door (specs 014 / 015) and asks the door for its issuers
(`AclSignIns.discover`); it gains the client-credentials flow and the exchange.

```java
AclPool pool = AclPool.builder("jdbc:acl://hugr.example.org:32010")
		.workload(Credential.file(Path.of("/var/run/secrets/hugr/token")))
		// or .clientCredentials("mcp", secret) / .clientAssertion("mcp", token) / .nativeUser("mcp-pool", password)
		.exchange("hugr")                                          // or nothing: users' tokens go as they are
		.maxSize(16)
		.build();
try (Connection c = pool.getConnection(ActAs.token(userToken));
     PreparedStatement ps = c.prepareStatement("SELECT id, amount FROM sales.orders WHERE region = ?")) {
	ps.setString(1, "north");
	try (ResultSet rs = ps.executeQuery()) { ... }
}
DataSource own = pool;                                       // javax.sql.DataSource: the pool's own principal
DataSource asUser = pool.actingFor(ActAs.token(userToken));  // a view per request, for JdbcTemplate and the like
```

- Arrow keeps a connection's bearer as one of the call options its handler sends; the pool replaces that option by its
  own (`PoolBinding`), which puts the current bearer and the user's token on every call, a statement's close included. A
  pool does not open when Arrow has moved it.
- `PoolError.of(exception)` says what an error means (the user's token, act-as, the exchange, a lost session, a
  timeout...), a framework's wrapped exception included; the exception itself stays the driver's.
- A lease acting for a user refuses a transaction and the session's catalog / schema (`SESSION_STATE`), so Spring's
  `@Transactional` over `actingFor` is refused; the pool's own lease may, and its session ends with it (a `USE` too).
- `Credential.from(name, callable)` takes any other source: the jar carries no cloud's SDK.

## Security

- The user's token, and a token exchanged for it, go only into the `x-acl-act-as` header of the lease they were given
  to (and the exchange's request to the IdP); never into a log, an exception's text, a `toString`, a metric label. The
  affinity key is `iss` + `sub` (claims, not the token); the exchange cache's key is a hash.
- **A call keeps the user it began under**, whatever happens to its lease: the user is read when the call starts, before a
  bearer's renewal. A lease given back while a call of its own still runs (a timeout's thread) does not free the session
  under it: in Go the session comes back when that call ends, and only its context ends it sooner (the owner,
  2026-12-21); in Python and Java the call is cancelled and the session discarded. What is kept from a lease given back -
  a statement, `DatabaseMetaData` - makes no call. (Found in a review of the Java pool: one execute is several RPCs, and
  the later ones went out as the next user, or as the pool.)
- A token no header can carry (a control character, a space) is refused before the call: gRPC-Java drops such a header,
  and the call would be the pool's own.
- The pool's own lease that ran anything but a query, a write or a `COPY` ends its session: judged by the text's first
  word, unsure is yes. It costs a new session and decides no right.
- The pool's principal is the service's: the right to act for users is the policy's (`ALTER ROLE <pool> SET ACT FOR
  ROLES (…)`), never the library's. The library adds no trust; every decision is the node's. An exchange gives the
  service nothing the IdP's own rule for its client does not.
- Secrets (a client secret, a native user's password) are read from a file or the environment at each sign-in, never
  an argument string that ends up in a process list or a configuration, and never kept between sign-ins. Tokens live in
  memory only.
- The IdP chosen automatically is one the node already trusts, so the choice adds no trust either.
- A workload token is the narrowest credential a service can hold: its audience is the platform's (a token for another
  audience is refused there), its lifetime the kubelet's or the cloud's (minutes to an hour), and whoever runs the
  workload owns its identity; the library never asks for a broader one (a cloud key, a kubeconfig).

## Testing

- **Unit** (each language): a fake Flight SQL server that records headers - the header on GetFlightInfo AND DoGet and
  on a prepared statement's calls, absent on the pool's own lease and after release; the refusals a lease makes
  itself; affinity; a lost session discarded; the bearer refreshed; the IdP chosen when the door offers one and refused
  (with the names) when it offers two; a native sign-in renewed before its ticket's `exp`; an exchange made once per
  user token and again after its `exp`, never written.
- **e2e** (`dev/clients-e2e.sh`: a Keycloak and a node of its own; Keycloak's realm `cluster` plays a cluster's issuer,
  a client of it the pod) (a policy with a pool role that may act for two users): two users on one pool session
  read their own slices (row-level security by a claim), the pool's own lease reads nothing, a user the pool may not
  act for is refused with the typed error, a transaction under act-as refused by the lease, a prepared statement per
  user, a node session killed (`acl_session_kill`) replaced at the next acquire, the pool's token refreshed (a
  short-lived client token); the pool's principal a native user (`CREATE USER … ROLES (pool)`); users' tokens issued for
  another audience and exchanged (Keycloak's standard token exchange on the service's client in `dev/keycloak.sh`); a
  workload token from a file, replaced on disk while the pool runs and the new one used, directly and as Keycloak's
  client assertion.
- **The platform**: hugr-platform's demo checker moves to the Go library (`check_act_as` through the front) once it
  is released, running in a namespace of its own with a projected token and no secret.

## Decisions (the owner, 2026-12-20)

1. Names: the Go module `github.com/hugr-lab/acl-clients/go` with `aclpool` (tags `go/vX.Y.Z`), the Python distribution
   `hugr-acl` / module `hugr_acl` on PyPI, Java inside `acl-jdbc`.
2. Affinity on by default.
3. The asyncio pool in Python's first version.
4. Order: Go (the platform's MCP service and the demo checker are Go), the ADBC driver (spec 019, which Python's
   package carries), Python, Java.
5. The user's token: as it is, or exchanged by the library (above) - not left to each service.
6. Python's pool sits on the ADBC driver of spec 019 and binds a lease with its service option `acl.act_as` ("in ADBC
   we keep it as a service option"): the sign-in and the exchange are written once, in Go.
7. Deployment: a service's identity is its workload's where it can be (above); a credential is always a source, never
   a value. The cloud credentials of the nodes' sources are not this spec's, and not tresor's for now.
8. One documentation for every client (JDBC, DBeaver, the ADBC driver, the pools, signing in, a service next to the
   platform), embedded in the platform's documentation site as the node's pages are (hugr-platform specs 029, 032).

## Alternatives considered

- **A connection per user** (HikariCP + the driver with the user's token): what the pool exists to avoid - a session,
  a token exchange and a tresor grant per user, and a seat under `acl_max_sessions` each.
- **Go's `database/sql`**: its pool hands a connection to any caller and gives no hook per lease, so the user would
  ride the context; possible later as an adapter over `aclpool`, not instead of it.
- **Arrow's Flight SQL client in Java, without JDBC**: per-call headers without reflection, but Java services speak
  JDBC; kept as the fallback if Arrow's handler internals stop being reachable.
- **Python over `adbc-driver-flightsql` with a sign-in of its own**: the discovery, the native sign-in, the client
  credentials and the exchange written a second time; the ADBC driver of spec 019 has them once.
- **The Flight SQL driver's own OAuth options** (`adbc.flight.sql.oauth.flow` = `client_credentials` /
  `token_exchange`): they need the token endpoint by hand and exchange one subject token per database, not one per
  user per lease; no native sign-in.
- **The header on every statement by hand** (no library): every service re-learns the session's warm-up, the
  refusals and the token refresh - the reason for this spec.
