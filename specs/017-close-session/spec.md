# Spec 017: a connection's close ends its session on the node

- **Status**: implemented
- **Date**: 2026-12-14
- **Author**: the owner's ask, relayed from the hugr-platform load test (hugr-node at duckdb-acl 6108b58), Claude
- **Builds on**: duckdb-acl specs 044 (a session ends when nobody ends it: `acl_session_idle_timeout`, 900 s), 050 (a
  Flight session IS a connection; `CloseSession` ends it when the token speaks for it - the bearer and the cookie)

## Problem

A JDBC connection's `close()` left its session on the node until the idle timeout. In the load test, two minutes after
the load the `users` nodes still held 8 Flight sessions of the JDBC workers' client - 4 users x 2 connections - closed
by the idle sweep (`acl.sessions.closed{door=flight,how=idle}`); a node drained for a scale-down waited for them, and
the group came back to rest in 838-895 s against the test's 900 s.

The cause is Arrow's Flight SQL JDBC (19.0.0), which the driver is built on: `ArrowFlightSqlClientHandler.close()` sends
`CloseSession` only `if (catalog.isPresent())`, and the driver never passes Arrow's `catalog` (a catalog is a `USE`,
spec 006 - the door refuses Arrow's session option). `AclConnection` forwarded `close()` to Arrow, so nothing sent it.
Every client on the driver - DBeaver included - left a session per connection for 15 minutes, counted against
`acl_max_sessions` and its group's `max_sessions`.

## Design

- `AclConnection.close()` sends Flight SQL's `CloseSession` first (`FlightSessionEnd.send`), then closes Arrow's
  connection. It goes on Arrow's own client (reached as the ingest reaches it, spec 009: `getClientHandler` ->
  `sqlClient`, `getOptions`) - so it carries the connection's bearer (the call options) and the session's cookie
  (Arrow's cookie middleware): the door closes the session only when the token speaks for it, and a front routes the
  call to the session's node by the cookie (hugr-platform spec 002).
- Bounded and benign: the call has a 5 s deadline (a node gone must not hold the client's close); any failure - a node
  without it (UNIMPLEMENTED), one that is draining or gone (UNAVAILABLE), an Arrow whose internals moved - is ignored,
  as Arrow treats it; the session then ends at its idle timeout, as before. A connection that made no call has no
  cookie: the door answers `CLOSED` and ends nothing.
- After the statements: the connection's open statements (Avatica's `statementMap`) are closed first, as Arrow's own
  close does before its client - a prepared statement's close is a call under the session's cookie, which after the
  `CloseSession` would name a session gone (and a node may seat a new one for it).
- Not twice: when Arrow's connection names a catalog (not the driver's path), Arrow's close sends it - ours does not; a
  closed connection sends nothing. A connect refused after a call (a view-as refusal) ends its session the same way.

### Other clients in this repo

- ADBC (Go 1.12, and the Python example on it) sends `CloseSession` on every connection's close - no gap.
- The .NET example (Apache.Arrow.Flight.Sql's client, no driver) now ends its session with a `CloseSession` action at
  its end.
- The Java example is Arrow's driver unwrapped: its close has Arrow's gap (no catalog) - said in its comment; the acl
  driver is the one that ends the session.

## Testing

- `AclCloseSessionTest` (unit, an in-process Flight SQL server that hands out a cookie): a close without a catalog
  sends one `CloseSession` with the connection's bearer and the session's cookie; a node that answers UNAVAILABLE or
  UNIMPLEMENTED never fails the close; a second close sends nothing; a prepared statement left open is closed (under
  the live cookie) before the session. It fails without the fix (no `CloseSession`), and the last case without the
  statements closed first.
- The node's side - the session gone at once - is duckdb-acl's `CloseSession` (spec 050); the load test (hugr-platform)
  checks the group back at rest right after the run.

## Alternatives considered

- **Passing Arrow a `catalog`** so its close sends it: the door refuses Arrow's catalog session option (a catalog is a
  `USE`), and it would tie the fix to a side effect.
- **A shorter idle timeout on the node**: shortens every idle session, not just the closed ones.
- **A patched Arrow**: the driver is Arrow's shaded jar; a fix upstream would remove this, until then the driver ends
  its own session.
