# Spec 018: a service's pool - connections that act for their users (Go, Python, Java)

- **Status**: draft
- **Date**: 2026-12-19
- **Author**: the owner's ask (a pool like pgx's `pgxpool`, with an "impersonate as" option on what it hands out), Claude
- **Builds on**: duckdb-acl spec 223 (`x-acl-act-as` on a pool's durable Flight session; hugr-node v0.6.6), spec 050
  (a Flight session IS a connection, kept by its cookie), spec 059 (token binding), spec 135 (a session moves between
  nodes by its state cookie); hugr-platform spec 002 (the front routes by the `acl_node` cookie); tresor spec 061 (a
  pool's user's secrets). Verified on the platform's demo stand (hugr-platform #98, `check_act_as`).

## Problem

A service in front of the platform - the MCP server for agents first, a GraphQL or REST interface next - serves many
users and must not hold a node session per user: a session is a held duckdb connection, a seat under
`acl_max_sessions`, a token exchange and a delegation grant at tresor. Since duckdb-acl spec 223 a node lets ONE
session of the service's own principal run a statement as a user: each call carries the user's token as
`x-acl-act-as`, the statement is decided with the user's rights and secrets, and runs on the pool's connection in the
pool's resource group.

That contract is a header on every RPC of a statement, on a durable session, with refusals a client must not trip into
(transactions, session options, a per-call session). Every service would write the same plumbing: N sessions kept
open through the front, the pool's own token refreshed, the user's header on each call and off again, a lost session
replaced. This spec gives that plumbing once, in the three languages services are written in, with the shape Go's
`pgxpool`, Python's `psycopg_pool` and Java's DataSource pools have taught everyone: **acquire a connection from the
pool, use it, release it** - with one option on the acquire: **act as** a user.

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
- **The user's token** is the caller's: a string, or a source the lease asks before each call (a long lease outlives a
  short token). The library never verifies it (the node does) and never logs it. It reads two claims, unverified,
  for the affinity below (`iss`, `sub`) and `exp` to refuse an expired token without a round trip.
- **The pool's own token** comes from a token source: OAuth client credentials built in (the issuer's token endpoint
  from its discovery document, the secret read from a file or the environment), or the caller's own source. It is
  refreshed ahead of its `exp` and put on each session at acquire. Under `acl_session_token_binding='connect'` a stale
  bearer still runs an open session, but it opens no new one - and a session opens anew whenever the front moves it.
- **Affinity**: an acquire for a user prefers an idle session that last served that user (`iss` + `sub`). The node
  keeps a record per (pool session, user) - a token exchange at the IdP and a delegation grant at tresor when it
  opens, `acl_max_acting_records` (256) per session; spreading one user over every session multiplies both. When no
  such session is idle, any idle one is taken: affinity never makes an acquire wait.
- **A lost session is replaced, a statement is not re-run.** A session the node no longer knows, a node that is gone
  or draining (`UNAVAILABLE`), a stream cut mid-way: the connection is discarded and the error goes to the caller (it
  knows whether its statement may run twice - pgx's rule). The next acquire opens a fresh session. A session a front
  moves keeps working (spec 135) and needs nothing from the pool.
- **Health and rotation**: an idle session is touched before the node's idle timeout would end it
  (`HealthCheckPeriod`, below `acl_session_idle_timeout`, 900 s by default, by `GetSessionOptions` - the pool's own
  call); `MaxConnLifetime` closes a session after its time (with `CloseSession`, duckdb-acl spec 050 / our spec 017)
  so that after a scale-out the pool spreads over the new nodes; `MaxConnIdleTime` closes what is above `MinConns`.
- **Errors are typed**: the pool may not act for the user (`act_as`: none of the user's roles, an administering role),
  the user's token refused (expired, unknown issuer or client), the session lost, the node draining; anything else is
  the node's message, unchanged.
- **Stats**: sessions open / idle / leased, acquires and their waits, leases per user mode (own / acting), sessions
  replaced - pgxpool's `Stat()`, each language's way.

## The three libraries

Each is built on the Flight SQL stack the language already uses here (the examples, the JDBC driver), so a result is
that stack's own (Arrow record batches in Go and Python, a `ResultSet` in Java) and nothing is re-implemented.

### Go: `github.com/hugr-lab/acl-clients/go/aclpool`

Over ADBC's Flight SQL driver (arrow-adbc `driver/flightsql`): each session is an `adbc.Connection` opened with the
cookie middleware (one jar per connection); headers are the driver's `adbc.flight.sql.rpc.call_header.<name>` options
- on the connection for the pool's bearer, on each statement for `x-acl-act-as` (a statement's headers ride its
GetFlightInfo and its DoGet). The token source is `golang.org/x/oauth2`'s.

```go
pool, err := aclpool.New(ctx, aclpool.Config{
	URI:      "grpc+tls://hugr.example.org:32010",
	Token:    aclpool.ClientCredentials("https://idp.example.org/realms/hugr", "mcp", aclpool.SecretFile("/run/secrets/mcp")),
	MaxConns: 16,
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

### Python: `hugr-acl` (import `hugr_acl`)

Over ADBC's Flight SQL driver (`adbc_driver_flightsql`, the Go driver underneath: the same options, the same
behaviour). A lease hands out the DBAPI connection, opened with autocommit ON (ADBC's DBAPI default is off, which
would open a transaction - refused under the header). An asyncio pool for async servers (an MCP server is one) runs the
driver's calls on threads; the driver releases the GIL.

```python
from hugr_acl import Pool, AsyncPool, client_credentials

pool = Pool("grpc+tls://hugr.example.org:32010",
            token=client_credentials("https://idp.example.org/realms/hugr", "mcp", secret_file="/run/secrets/mcp"),
            max_size=16)
with pool.connection(act_as=user_token) as conn:
    with conn.cursor() as cur:
        cur.execute("SELECT id, amount FROM sales.orders WHERE region = ?", ("north",))
        table = cur.fetch_arrow_table()

apool = AsyncPool("grpc+tls://hugr.example.org:32010", token=..., max_size=16)
async with apool.connection(act_as=user_token) as conn:
    table = await conn.fetch_arrow("SELECT count(*) FROM sales.orders")
```

### Java: `AclPool` in `io.github.hugr-lab:acl-jdbc`

Over our JDBC driver, so a lease is a `java.sql.Connection` and everything JDBC (JdbcTemplate, jOOQ, MyBatis) works on
it. Arrow's Flight SQL JDBC fixes a connection's headers at connect; the act-as header goes into the call options the
connection's handler sends on every call (`ArrowFlightSqlClientHandler.options`, reached the way `FlightIngest` /
`FlightSessionEnd` reach the handler: by reflection, pinned with Arrow's version, failing by name if it moves). The
driver gains the client-credentials flow for the pool's own token.

```java
AclPool pool = AclPool.builder("jdbc:acl://hugr.example.org:32010")
		.clientCredentials("mcp", Path.of("/run/secrets/mcp"))
		.maxSize(16)
		.build();
try (Connection c = pool.getConnection(ActAs.token(userToken));
     PreparedStatement ps = c.prepareStatement("SELECT id, amount FROM sales.orders WHERE region = ?")) {
	ps.setString(1, "north");
	try (ResultSet rs = ps.executeQuery()) { ... }
}
DataSource own = pool;                          // javax.sql.DataSource: the pool's own principal
DataSource asUser = pool.actingFor(userToken);  // a view per request, for JdbcTemplate and the like
```

## Security

- The user's token goes only into the `x-acl-act-as` header of the lease it was given to; never into a log, an
  exception's text, a `toString`, a metric label. The affinity key is `iss` + `sub` (claims, not the token).
- Release clears the header before the session goes back; a lease that failed mid-call is discarded rather than
  reused, so a header can never ride a later lease of another user.
- The pool's principal is the service's: the right to act for users is the policy's (`ALTER ROLE <pool> SET ACT FOR
  ROLES (…)`), never the library's. The library adds no trust; every decision is the node's.
- The client-credentials secret is read from a file or the environment, never an argument string that ends up in a
  process list.

## Testing

- **Unit** (each language): a fake Flight SQL server that records headers - the header on GetFlightInfo AND DoGet and
  on a prepared statement's calls, absent on the pool's own lease and after release; the refusals a lease makes
  itself; affinity; a lost session discarded; the bearer refreshed.
- **e2e** against `dev/node.sh` (a policy with a pool role that may act for two users): two users on one pool session
  read their own slices (row-level security by a claim), the pool's own lease reads nothing, a user the pool may not
  act for is refused with the typed error, a transaction under act-as refused by the lease, a prepared statement per
  user, the user's catalog in `GetObjects`, a node session killed (`acl_session_kill`) replaced at the next acquire,
  the pool's token refreshed (a short-lived client token).
- **The platform**: hugr-platform's demo checker moves to the Go library (`check_act_as` through the front) once it
  is released.

## Alternatives considered

- **A connection per user** (HikariCP + the driver with the user's token): what the pool exists to avoid - a session,
  a token exchange and a tresor grant per user, and a seat under `acl_max_sessions` each.
- **Go's `database/sql`**: its pool hands a connection to any caller and gives no hook per lease, so the user would
  ride the context; possible later as an adapter over `aclpool`, not instead of it.
- **Arrow's Flight SQL client in Java, without JDBC**: per-call headers without reflection, but Java services speak
  JDBC; kept as the fallback if Arrow's handler internals stop being reachable.
- **The header on every statement by hand** (no library): every service re-learns the session's warm-up, the
  refusals and the token refresh - the reason for this spec.

## Open questions (the owner's)

1. Names: the Go module path `github.com/hugr-lab/acl-clients/go/aclpool` (tags `go/vX.Y.Z`), the Python distribution
   `hugr-acl` / module `hugr_acl` on PyPI, Java inside `acl-jdbc` rather than an artifact of its own.
2. Affinity on by default.
3. The asyncio pool in Python's first version (MCP servers in Python are async).
4. Order: Go first (the platform's MCP service and the demo checker are Go), then Python, then Java.
5. Where a user's token comes from is the service's (MCP auth): either the IdP mints it for the nodes' audience (a token
   exchange, RFC 8693, by the service) or the policy has a client for the service's audience. A helper for the exchange
   could live here; this spec leaves it to the MCP service's spec.
