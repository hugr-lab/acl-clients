"""Connections and pools for duckdb-acl nodes and the hugr platform.

`hugr_acl.dbapi.connect` is one person's or service's connection; `Pool` and `AsyncPool` are a service's, whose leases
run statements as the service's users.
"""
from . import dbapi
from ._auth import (Credential, Principal, assertion, azure, aws, client_credentials, exchange, gcp, native_user, secret_env,
                    secret_file, token_file, workload)
from ._errors import (ActAsRefused, Error, ExchangeRefused, IdPNotChosen, NodeDraining, PoolClosed, PoolTimeout,
                      SessionLost, SessionStateRefused, UserTokenRefused)
from ._async import AsyncConnection, AsyncPool
from ._pool import Connection, Cursor, Pool, Stat

__all__ = ["ActAsRefused", "AsyncConnection", "AsyncPool", "Connection", "Credential", "Cursor", "Error",
           "ExchangeRefused", "IdPNotChosen", "NodeDraining", "Pool", "PoolClosed", "PoolTimeout", "Principal",
           "SessionLost", "SessionStateRefused", "Stat", "UserTokenRefused", "assertion", "aws", "azure",
           "client_credentials", "dbapi", "exchange", "gcp", "native_user", "secret_env", "secret_file", "token_file",
           "workload"]
