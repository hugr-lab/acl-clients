# A service's pool

A service that runs statements for its users - an MCP server, an API, a web application - holds one pool of sessions.
Each session is the service's own. A lease of one can **act as a user**: every statement it runs is then decided by that
user's rights, row filters and masks, and audited as that user's. The service's own rights play no part; the pool is
only the channel.

There is one in Go, Python and Java, and they behave the same: `github.com/hugr-lab/acl-clients/go/aclpool`, the Python
package [`hugr-acl`](adbc.md#python), and `AclPool` in the [JDBC driver](jdbc.md)'s jar.

## What the administrator allows

The service's role may act only for the roles the policy names:

```sql
ALTER ROLE mcp SET ACT FOR ROLES (analyst, manager);
```

A user none of whose roles is listed is refused, and so is one who administers the node. Next to the platform, the
service and this rule are declared in the platform's first policy.

## Go

```go
import "github.com/hugr-lab/acl-clients/go/aclpool"

pool, err := aclpool.New(ctx, aclpool.Config{
	URI:       "grpc+tls://sql.example.com:443",
	Principal: aclpool.Workload(aclpool.TokenFile("/var/run/secrets/hugr/token")),
	MaxConns:  16,
})
defer pool.Close()

conn, err := pool.Acquire(ctx, aclpool.ActAs(userToken))
if err != nil {
	return err
}
defer conn.Release()
rows, err := conn.Query(ctx, "SELECT id, amount FROM sales.orders WHERE region = ?", "north") // array.RecordReader
```

`pool.Query` and `pool.Exec` take a lease for one statement.

## Python

```python
from hugr_acl import AsyncPool, Pool, token_file, workload

pool = Pool("grpc+tls://sql.example.com:443", max_size=16,
            principal=workload(token_file("/var/run/secrets/hugr/token")))
with pool.connection(act_as=user_token) as con:
    rows = con.execute("SELECT id, amount FROM sales.orders WHERE region = ?", ("north",)).fetchall()

async with AsyncPool("grpc+tls://sql.example.com:443", principal=...) as pool:
    async with pool.connection(act_as=user_token) as con:
        table = await con.fetch_arrow("SELECT count(*) FROM sales.orders")
```

A cancelled task of `AsyncPool` cancels its statement on the node.

## Java

```java
AclPool pool = AclPool.builder("jdbc:acl://sql.example.com:443")
    .workload(Credential.file(Path.of("/var/run/secrets/hugr/token")))
    .maxSize(16)
    .build();
try (Connection c = pool.getConnection(ActAs.token(userToken));
     PreparedStatement ps = c.prepareStatement("SELECT id, amount FROM sales.orders WHERE region = ?")) { ... }

DataSource asUser = pool.actingFor(ActAs.token(userToken));   // for JdbcTemplate, jOOQ, MyBatis
```

## Who the pool is

| | Go | Python | Java |
| --- | --- | --- | --- |
| the workload's identity | `Workload(source)` | `workload(source)` | `.workload(source)` |
| a service account, proven by the workload's token | `ClientCredentials(id, Assertion(source))` | `client_credentials(id, assertion(source))` | `.clientAssertion(id, source)` |
| a service account with a secret | `ClientCredentials(id, Secret(SecretFile(path)))` | `client_credentials(id, secret_file(path))` | `.clientCredentials(id, Credential.file(path))` |
| a user of the node's own | `NativeUser(name, SecretFile(path))` | `native_user(name, secret_file(path))` | `.nativeUser(name, Credential.file(path))` |

The sources are on [Signing in](sign-in.md#a-service).

Microsoft Entra gives a service account a token only for a scope, `api://<the platform's application>/.default`:

| Go | Python | Java |
| --- | --- | --- |
| `ClientCredentials(id, auth, "api://…/.default")` | `options={"acl.scope": "api://…/.default"}` | `.scope("api://…/.default")` |

## The user's token

Pass the access token the user's request came with. When a lease may outlive it, pass a function instead: it is asked
again as statements run (`ActAsSource` in Go, a callable in Python, `ActAs.token(Supplier)` in Java).

The token must be one the node accepts: of an issuer it trusts, for the platform's audience. If your users' tokens are
for your service only, have the pool **exchange** them at the identity provider (OAuth 2.0 token exchange, RFC 8693):

| Go | Python | Java |
| --- | --- | --- |
| `UserTokens: &aclpool.Exchange{Audience: "hugr"}` | `user_tokens=exchange("hugr")` | `.exchange("hugr")` |

The pool's own service account makes the exchange, unless you name another client. What was exchanged is kept in memory
until it nears its end. An identity provider without RFC 8693, such as Microsoft Entra, needs tokens that are for the
platform already.

## The session is the pool's

A lease that acts for a user runs statements and nothing else: no transaction, no `USE`, no temporary table, no session
option. A request's next statement may run on another session, so nothing should depend on one. The pool's own lease may
change its session; such a session is not handed to anyone else. That is any statement of its own but a query, a write
or a `COPY`: a `BEGIN`, a `SET`, a `CREATE`.

Give a lease back when its work is done. To stop a statement that runs, in Go cancel its context: `Release` cancels
nothing, and the session stays taken until the call has ended. In Python and Java, giving back a lease whose statement
still runs in another thread cancels that statement, and the session ends with it.

A user is given the session that served them last when it is idle. It spares the node work and changes no result.

## Errors

| Meaning | Go (`errors.Is`) | Python | Java (`PoolError.of(e)`) | What to do |
| --- | --- | --- | --- | --- |
| the user's token is refused | `ErrUserToken` | `UserTokenRefused` | `USER_TOKEN` | have the user sign in again |
| the pool may not act for this user | `ErrActAs` | `ActAsRefused` | `ACT_AS` | an administrator's to allow |
| the exchange was refused | `ErrExchangeRefused` | `ExchangeRefused` | `EXCHANGE` | check the client's right to exchange |
| the session is lost | `ErrSessionLost` | `SessionLost` | `SESSION_LOST` | take a new lease; see below |
| the node is draining | `ErrDraining` | `NodeDraining` | `DRAINING` | the same |
| a transaction or a session change under a user | `ErrSessionState` | `SessionStateRefused` | `SESSION_STATE` | use the pool's own lease |
| several identity providers, none named | `ErrIdPNotChosen` | `IdPNotChosen` | `IDP_NOT_CHOSEN` | name the issuer |

When a session is lost, whether its statement ran is not known. The pool never repeats a statement by itself: repeat a
read, and check before you repeat a write. Any other error is the statement's own, a refusal of the user's rights
included.
