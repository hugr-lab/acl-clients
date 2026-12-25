# hugr-acl

Python connections to [duckdb-acl](https://hugr-lab.github.io/duckdb-acl) nodes and the hugr platform. The wheel carries
the ADBC driver, which signs in, renews its tokens and keeps the session.

## A person or a job

```python
from hugr_acl import dbapi

with dbapi.connect("grpc+tls://sql.example.com:443") as con, con.cursor() as cur:  # signs in through the browser
    cur.execute("SELECT * FROM sales.orders LIMIT 10")
    print(cur.fetch_arrow_table())
```

A keyword is the driver's option `acl.<keyword>`: `dbapi.connect(uri, flow="device", issuer="corp")`.

## A service, whose statements run as its users

```python
import hugr_acl

pool = hugr_acl.Pool("grpc+tls://sql.example.com:443", max_size=16,
                     principal=hugr_acl.workload(hugr_acl.token_file("/var/run/secrets/hugr/token")))

with pool.connection(act_as=user_token) as con:       # the user's rights, the pool's session
    rows = con.execute("SELECT * FROM sales.orders WHERE day = ?", (day,)).fetchall()
with pool.connection() as con:                        # the pool's own principal
    con.execute("SELECT 1")
```

`act_as` is the user's token, or a callable that answers it: asked before each statement, so a lease may outlive a token.
`AsyncPool` is the same for asyncio: `fetch_arrow`, `fetch_all`, `execute`, and a cancelled task cancels its statement.

A pool signs in as `workload(...)` (a Kubernetes, Google, Azure or AWS identity: no secret at all),
`client_credentials(id, secret_file(...))` or `client_credentials(id, assertion(token_file(...)))`, or
`native_user(name, secret_file(...))`. Credentials are named by where they are read and are read again at each sign-in,
so a rotated one needs no restart. `issuer` is needed only when the node offers several identity providers.
`user_tokens=hugr_acl.exchange("<audience>")` exchanges each user's token for one the platform takes.

A lease acting for a user runs no transaction and changes no session option: the session is the pool's. The errors say
what to do: `UserTokenRefused` (the user signs in again), `ActAsRefused` (the pool may not act for this user),
`SessionLost` and `NodeDraining` (the next lease opens a new session; whether the statement ran is not known).

## A policy kept in files

`pip install "hugr-acl[policy]"` adds the command `hugr-policy`: it plans and syncs a node's policy from a repository, by
hand or in CI. See [docs/policy.md](https://github.com/hugr-lab/acl-clients/blob/main/docs/policy.md).

## Development

```sh
pip install -e "python[test]" && (cd python && pytest)   # the driver: a wheel's, or a manifest named acl
python/build_wheel.sh                                     # the wheel of this platform
dev/clients-e2e.sh                                        # on a real node and Keycloak
```
