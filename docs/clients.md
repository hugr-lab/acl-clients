# Clients

Which client to use for what. Each one connects to the platform's front, or to a duckdb-acl node on its own, and signs
in there the same way ([Signing in](sign-in.md)).

| You have | Use |
| --- | --- |
| a person at a desk, exploring and administering | the [DBeaver plugin](dbeaver.md) |
| a JDBC tool: DBeaver, DataGrip, a BI server, Spark | the [JDBC driver](jdbc.md) |
| a notebook, a script, a job in Python | [`hugr-acl`](adbc.md#python), its `dbapi` |
| a program in Go, R, C, C++, Rust or .NET | the [ADBC driver](adbc.md) |
| **a service that runs statements for its users** - an MCP server, an API, a web application | a [service's pool](pools.md): Go, Python or Java |

All of them speak Arrow Flight SQL. A stock Flight SQL driver connects too, with a token you obtain yourself; these add
the sign-in, the token's renewal and, for a service, acting for a user.
