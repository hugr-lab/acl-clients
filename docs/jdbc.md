# JDBC driver

`jdbc:acl://host:port` connects a JDBC tool or a program to the platform's front, or to a duckdb-acl node. The driver
signs the user in, then works as Apache Arrow's Flight SQL JDBC driver, with the parts a tool needs added: the
principal's own catalog, duckdb's types, bulk loads.

It is on Maven Central as `io.github.hugr-lab:acl-jdbc`; the release's `acl-jdbc-VERSION-all.jar` is the single file a
tool like DBeaver loads.

## How a connection gets its token

A **user name and password** sign in at the node. The driver sends them to the door's Flight Handshake as Basic
credentials, and the door answers a bearer. The node first looks for a user of its own (a native user), then runs the
password grant of an IdP it trusts as one of its clients that allows it. No issuer is chosen for this sign-in: the node
picks, and the IdP never sees the driver. The bearer is kept in memory until its own `exp`, keyed by the node, the user
and the password.

`account` names which account a user name and password are:
- `auto` (the default) lets the node decide, as above.
- `native` is a user of the node's own: an unknown login is refused like a wrong password, and the password never
  reaches an IdP.
- `idp` is an identity provider's account: the node does not check its own users, and runs the password grant of the
  IdP that `issuer` / `client` name (needed when the node has several password clients).

The driver sends them as `x-acl-sign-in` / `x-acl-issuer` / `x-acl-client` on the Handshake. An older node ignores
them and decides as with `auto`.

The browser and device sign-ins are the IdP's:

1. **Which issuer and client.** The driver asks the door, over its Flight Handshake (`discover-auth`,
   no credentials needed), which OIDC issuers it trusts and, for each, the clients a driver may sign
   in as - a public client id and the flows it runs. It takes the first issuer
   with a client for the flow it runs, and that issuer's first such client. `issuer` (a URL, or the
   door's name for it) and `client` (the door's name for a client) choose instead; `clientId` uses a
   client id of your own. With `discovery=false`, `issuer` and `clientId` are required.
2. **A token already held.** Tokens are cached per issuer, client and sign-in. A token that is still
   valid is reused. One that has expired is refreshed silently with the refresh token.
3. **Otherwise, sign in** (`flow`):

   | flow | what happens | use it for |
   | --- | --- | --- |
   | `authcode` | the system browser opens the IdP's login page; the driver catches the redirect on `127.0.0.1` (authorization code + PKCE) | desktop tools - the default when a browser is available |
   | `device` | a small window (or stderr) shows a code to enter at the IdP's page on any device | no browser on this machine |
   | `password` | `user` / `password` go to the node, which signs in its own user or an IdP account (see above) | tools that only have those fields; a node's own users |
   | `token` | `token` is used as given, never refreshed | scripts, a token from elsewhere |
   | `auto` (default) | `token` if set, else `password` if user and password are set, else `authcode` if a browser is available, else `device` | |

Connections opened at the same moment share one sign-in, so a tool that opens three connections
shows one browser window.

The door checks the token when the connection is made. After that, the connection is a session on
the node that lasts until it is closed or idle. `close()` ends it on the node at once (Flight SQL's `CloseSession`) - without it the node
would keep it until its idle timeout, counted against its session limits. A token that expires in the middle of a
connection does not break it while its node is there. The next connection gets a fresh token, silently.

## Properties

Set them in the URL (`jdbc:acl://door:32800?flow=device`) or as JDBC properties; a property wins over
the URL.

| property | default | |
| --- | --- | --- |
| `flow` | `auto` | `auto`, `authcode`, `device`, `password`, `token` |
| `user`, `password` | | for `flow=password`: sent to the door's Handshake only, over the connection's TLS |
| `account` | `auto` | which account a password sign-in is: `auto`, `native` (the node's own user), `idp` (an IdP's; `issuer` / `client` name which) |
| `token` | | for `flow=token` |
| `issuer` | the door's | the OIDC issuer of a browser or device sign-in, by URL or by the door's name; must be one the door trusts. A password sign-in ignores it: the node picks |
| `client` | the door's | the door's client of a browser or device sign-in, by name (`acl_clients()` on the node) |
| `clientId` | the door's | a **public** client id of your own instead of the door's clients (no secret lives in a desktop driver) |
| `scope` | `openid` | |
| `tokenCache` | `memory` | `memory` (this JVM), `file` (also across restarts), `none`. A password sign-in is kept in memory only, keyed by the password too |
| `tokenCacheFile` | `~/.acl-jdbc/tokens.json` | owner-only (0600) where the OS supports it |
| `loginTimeout` | `300` | seconds to wait for a browser or device sign-in |
| `redirectPort` | `0` | the loopback port for the browser redirect; `0` = any free port |
| `discovery` | `true` | ask the door for its issuers and clients |
| `catalog`, `schema` | the principal's main catalog | where the connection starts: `USE <catalog>` / `USE SCHEMA <schema>` once connected (Arrow's own `catalog` is a Flight session option the door refuses) |
| `acl.viewAs` | none | an administrator's connection as a role sees the catalog: metadata only, no rows. Declared on every call (the header `x-acl-view-as`), so a session the node seats afresh - after an idle timeout, a restart, another node - is in the mode again; the connect makes one call and a refusal fails it (never your own view under the role's name). Needs `acl.mode=data` and no `catalog` / `schema` |
| `acl.mode` | `data` | `data`: every statement as written, the tree the principal's virtual catalog. `manage`: every statement behind `ACL ` (a text already starting with `ACL`, or one `USE`, as written; its leading comments dropped - the node's management grammar reads none). `native`: a native connection - the node's physical catalog as it is, statements, tree and `USE` alike; the passthrough scope's alone, the node refuses the connect to anyone else. In `data` a passthrough administrator writes `ACL NATIVE` before a statement that must be native |
| `nested` | `object` | STRUCT / MAP / LIST values from `getObject`: `object` (`java.sql.Struct`, `Map`, `java.sql.Array`) or `json` (one JSON text - BI tools, Spark) |
| `lineageFromEnv` | `true` | send `OPENLINEAGE_PARENT_ID` / `OPENLINEAGE_ROOT_PARENT_ID` (an orchestrator's task) as the node's lineage parent headers - each one the connection does not set itself (`x-openlineage-parent` / `x-openlineage-root-parent`) |

Every other property goes to Arrow's driver unchanged. The TLS ones are also used for discovery:

| property | default | |
| --- | --- | --- |
| `useEncryption` | `true` | TLS to the door |
| `disableCertificateVerification` | `false` | development only |
| `tlsRootCerts` | | PEM file with the CA that signed the door's certificate |
| `trustStore`, `trustStorePassword`, `useSystemTrustStore` | | Arrow's trust store settings |

## What a tool sees

The connection is Arrow's, wrapped where the door needs it said differently:

- **`setCatalog` / `setSchema`** run `USE "<catalog>"` / `USE SCHEMA "<schema>"`. `getCatalog` / `getSchema` read
  `current_database()` / `current_schema()`, kept until a `USE` through any statement of the
  connection. A `USE` needs a session of the client's own, and a schema needs a schema grant.
- **`DatabaseMetaData`**: Arrow's answers where the node now sends them (identifier quote, keywords,
  search escape, terms, catalog-at-start, transactions); the listings run as SQL
  on the principal's own surfaces - `information_schema.tables`,
  `duckdb_columns()`, `duckdb_functions()`, `acl_function_columns()`, `duckdb_types()`, `acl_keys()`,
  `acl_references()`, catalogs and schemas from `information_schema.schemata` (a nested schema by its
  path, `raw.eu`) - so they describe exactly what the principal can read, and an empty answer
  still has JDBC's columns. Every filter a tool passes goes into the SQL: nothing is listed whole and
  filtered afterwards, and nothing is cached. The listing SQL calls no function but those listings
  (an ordinary role reads its own tree through the function gate) and is never prefixed by
  `acl.mode`.
- **Results** name duckdb's types: `getColumnTypeName` is `STRUCT(city VARCHAR, ...)`,
  `DECIMAL(18,3)`, `VARCHAR[]` (the field metadata `ARROW:FLIGHT:SQL:TYPE_NAME`) - a prepared
  statement's `getMetaData` too, before it runs. A STRUCT value is a `java.sql.Struct` (`AclStruct`)
  at any depth, a LIST a `java.sql.Array` (`AclArray`) whose elements are those objects, a MAP a
  `Map`; `getObject(i, Struct.class / Array.class / Map.class / String.class)` answer the same. A
  `BIGNUM` or `BIT` (duckdb's own bytes on the wire) reads as its text.
- **Listings the node has nothing for** (indexes, privileges, UDTs, pseudo columns, super types and
  tables, attributes, row identifiers, version columns, client info properties) are empty, with
  JDBC's columns.
- **A prepared statement** refuses the methods that take SQL text (`executeQuery(String)`,
  `addBatch(String)`, ...), as JDBC 4.3 says.

## Bulk ingest and a load by key

JDBC has no call for a bulk load, so the driver's connection offers Flight SQL's ingest as `AclIngest`:

```java
AclIngest ingest = connection.unwrap(AclIngest.class);
long rows = ingest.ingest("stock", arrowIpcStream, AclIngest.Mode.MERGE);   // or ingest(catalog, schema, table, ...)
```

The rows are an Arrow IPC stream (an `InputStream`), so your own Arrow version never meets the driver's
shaded one. `Mode` is `APPEND`, `CREATE`, `REPLACE` - the protocol's own - or `MERGE` / `REMOVE`, the
node's loads by the table's declared `PRIMARY KEY`: `MERGE`
updates the rows whose key the stream carries and inserts the rest (a key given twice - its last row),
`REMOVE` deletes them. Every load needs the `ingest` capability on top of its verb (`insert`, `merge`,
`delete`). The load runs on the connection's session with its token and headers, in a transaction of its
own: the node refuses it while the connection has one open. Arrow's JDBC driver keeps its Flight SQL
client private, so the driver reaches it by reflection, pinned with the Arrow version in `pom.xml`.

## In a connection pool

A general pool (HikariCP, DBCP, an application server's) keeps connections of one user open. Three things to know:

- **`isValid` asks the node**, so the pool needs no test query. It runs no statement.
- **Keep the pool's maximal connection lifetime below the token's.** Another node does not take a connection whose token
  has expired: when its node stops, every call is refused with `acl: authentication failed`. `isValid` says so, and the
  pool opens a new connection, but a shorter lifetime spares it.
- **Close statements.** Behind the platform's front, a connection moves to another node when its own drains. An open
  `Statement`, `PreparedStatement` or transaction holds it there.

## A service's pool

A service that runs statements for its users takes `AclPool` from the same jar: see [A service's pool](pools.md).

## The IdP's client

The browser and device sign-ins run as the client id the door names (`ALTER ISSUER ... CLIENT ID`) or
`clientId`. That client must be **public** and allow:

- the standard flow, with PKCE S256 and a redirect URI of `http://127.0.0.1/*` (the driver listens
  on a free loopback port; RFC 8252);
- the device authorization grant;
- direct access grants, for `flow=password` only.

`dev/keycloak.sh` creates such a client (`acl-desktop`) in Keycloak.
