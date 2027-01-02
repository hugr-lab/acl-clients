# Spec 022: a JDBC connection that can move, and that a pool can check

- **Status**: implemented
- **Date**: 2027-01-02
- **Follows**: hugr-platform spec 040 (a Flight session leaves a node that drains), spec 017 (a close ends the session),
  spec 018 (a service's pool)

## Problem

The platform's front moves a Flight session off a node that drains, with the session's next statement. A session with an
open prepared statement stays, and so does one whose token has expired: its node serves it on, another node would not.
Checked with real drivers, ours had two gaps.

- **A Statement that runs twice never lets the session go.** Arrow's driver prepares every text on the node. It closes
  the prepared statement of a Statement's last text when the Statement is closed, and forgets the earlier ones: they stay
  open until the connection ends. In `AclPool` they stayed in a session handed on to other users.
- **`isValid` asked nobody.** Arrow's answers whether `close()` was called. Once the node of a session with an expired
  token is gone, every call of the connection is refused, for good. A general connection pool kept such a connection and
  handed it out again and again.

## Design

- **Before a Statement runs another text, what it ran before is closed** (`ArrowSession.closeLast`): the result, as JDBC
  says, then the prepared statement, by Arrow's own public `closeStatement`. In a pool's lease the gate does it
  (`PoolGate`), so that the close is a call of the lease, under its user's token. A Statement with `closeOnCompletion`
  is left alone: closing its result would close the Statement.
- **`isValid` asks the node** for the session's options (`ArrowSession.answers`), as `AclPool` does: it runs nothing. A
  refusal and a node that is not there are "no". A server without session options has answered, so "yes". A timeout is
  "no" only when no statement is open on the connection: while one runs or its result is read, the answer waits behind
  it, and a tool would drop a live connection. A pool closes the statements of a connection given back, so for a pool a
  timeout is always "no". A timeout of 0 waits for 30 seconds.

The Go and Python pools needed nothing: arrow-adbc closes each statement, and both pools ask the node already.

## Testing

- `AclPoolTest`, against a door that records its calls: a Statement run three times closes each text before the next, on
  a plain connection and on a lease, all as the same user; `isValid` for a node that answers, refuses, has no session
  options or does not answer in time, with and without a statement open, and for a closed connection. Both tests fail
  without the change.
- By hand, on two nodes behind the platform's front. The three pools at once, 8 threads over 4 sessions each, while the
  nodes drained in turn 22 times: 223 moves, no error, each user's rows their own, no session left behind (with the
  front ending a session its own node sent away, hugr-platform spec 040). A plain connection whose token expired works
  until its node goes; then `isValid` says no, and a new connection works. `isValid` beside a long query and beside a
  result being read says yes.
- By hand, HikariCP 7.1.0 over the driver, on the same two nodes. 8 threads over 4 connections while the nodes drained in
  turn 7 times: no error, and the connections moved 26 times; with the driver before this change, never, so a draining
  node kept them. Then the connections' tokens expired and a node was gone: the pool replaced the 2 connections it had
  there, and 24 of 24 leases worked; before, 18 of 24, and the dead connection stayed in the pool.

## Alternatives considered

- **A new token on a live connection**, as `AclPool` has: a connection would then move whatever its age. Arrow fixes the
  token at the connect, and a pool's maximal lifetime gives the same with a setting every pool has.
