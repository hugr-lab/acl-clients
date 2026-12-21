# ADBC driver

An [ADBC](https://arrow.apache.org/adbc/) driver that signs in: Arrow's Flight SQL driver with the platform's
[sign-in](sign-in.md) in front. Results are Arrow batches, with no conversion on the way.

It comes as a Python package, as a Go package, and as a C library that any language with an ADBC driver manager loads.

## Python

`hugr-acl` is a wheel on the [releases](https://github.com/hugr-lab/acl-clients/releases), one for each platform: Linux
(glibc 2.28 and later) on amd64 and arm64, macOS 13 and later on Apple silicon, Windows on amd64. The driver is inside.

```sh
pip install ./hugr_acl-<version>-py3-none-<platform>.whl
```

```python
from hugr_acl import dbapi

with dbapi.connect("grpc+tls://sql.example.com:443") as con, con.cursor() as cur:   # opens the browser
    cur.execute("SELECT * FROM sales.orders WHERE region = ?", ("north",))
    table = cur.fetch_arrow_table()
```

A keyword is the driver's option without its `acl.`:

```python
dbapi.connect(uri, flow="device")                                        # a code instead of a browser
dbapi.connect(uri, username="ann", password=getpass.getpass())           # a password, judged by the node
dbapi.connect(uri, client="etl", secret_file="/run/secrets/etl")         # a service account
dbapi.connect(uri, **{"workload.token_file": "/var/run/secrets/hugr/token"})   # a workload's identity
```

`dbapi.connect` opens a transaction with the first statement, as PEP 249 says; `autocommit=True` turns that off.

## Go

```sh
go get github.com/hugr-lab/acl-clients/go
```

```go
import "github.com/hugr-lab/acl-clients/go/acladbc"

db, err := acladbc.NewDriver(nil).NewDatabase(map[string]string{
	"uri":             "grpc+tls://sql.example.com:443",
	"acl.client":      "etl",
	"acl.secret_file": "/run/secrets/etl",
})
```

## Other languages

The [releases](https://github.com/hugr-lab/acl-clients/releases) have an archive for each platform,
`libadbc_driver_acl-<version>-<platform>.tar.gz`, with the library and the licences of what it links in. Put the library (`libadbc_driver_acl.so`, `libadbc_driver_acl.dylib`, `adbc_driver_acl.dll`) on the machine, and a manifest named
`acl.toml`, with the library's full path, where ADBC looks for drivers, for example the folder `ADBC_DRIVER_PATH` names:

```toml
manifest_version = 1
name = "acl"

[Driver]
entrypoint = "AdbcDriverAclInit"
shared = "/opt/adbc/libadbc_driver_acl.so"
```

The driver manager then loads it by the name `acl`.

## Options

Set on the database. Every other option goes to Arrow's Flight SQL driver.

| Option | Meaning |
| --- | --- |
| `uri` | `grpc+tls://host:port`: the platform's front, or a node |
| `acl.flow` | `auto` (default), `authcode`, `device`, `password`, `client_credentials`, `workload`, `token` |
| `acl.issuer`, `acl.client` | the identity provider and its client; needed when the node offers several |
| `acl.scope` | the scope asked of the identity provider |
| `username`, `password` | a password sign-in |
| `acl.account` | whose the password is: `auto`, `native` (the node's own user), `idp` |
| `acl.secret_file`, `acl.secret_env` | where a client's secret, or the password, is read |
| `acl.workload.source` | `file`, `gcp`, `azure`, `aws` |
| `acl.workload.token_file`, `acl.workload.audience` | the file; the audience asked of a cloud |
| `acl.workload.identity` | Azure: the client id of a user-assigned identity |
| `acl.workload.use` | `bearer` (default: the node trusts the workload's issuer) or `assertion` (it proves `acl.client` at the identity provider) |
| `acl.token` | a token you have |
| `acl.ca_file` | the CA that signed the node's certificate, when the system does not trust it |

With `auto` the driver takes the first that is given: a token, a user name, a workload, a client's secret; else the
browser, or a device code where none can be opened.

For a service that acts for its users, take a [pool](pools.md) rather than this driver by itself.
