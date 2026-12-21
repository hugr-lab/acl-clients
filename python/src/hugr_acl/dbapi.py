"""PEP 249 connections to a node, signed in by the ADBC driver this package carries."""
from __future__ import annotations

import pathlib
import sys

from adbc_driver_manager import dbapi as _dbapi
from adbc_driver_manager.dbapi import (BINARY, DATETIME, NUMBER, ROWID, STRING, DataError, DatabaseError, Date,
                                       DateFromTicks, Error, IntegrityError, InterfaceError, InternalError,
                                       NotSupportedError, OperationalError, ProgrammingError, Time, TimeFromTicks,
                                       Timestamp, TimestampFromTicks, Warning, apilevel, paramstyle, threadsafety)

from ._errors import typed


def driver() -> dict:
    """The driver to load: the library in this package, else the one a manifest named `acl` gives."""
    name = {"win32": "adbc_driver_acl.dll", "darwin": "libadbc_driver_acl.dylib"}.get(sys.platform, "libadbc_driver_acl.so")
    library = pathlib.Path(__file__).with_name(name)
    if library.exists():
        return {"driver": str(library), "entrypoint": "AdbcDriverAclInit"}
    return {"driver": "acl"}


def connect(uri: str, *, options: dict | None = None, autocommit: bool = False, **acl) -> _dbapi.Connection:
    """Connect to `grpc+tls://host:port`. A keyword is the driver's option `acl.<keyword>` (`flow="device"`,
    `issuer="corp"`, `ca_file="node.crt"`), `username` and `password` ADBC's own; `options` takes any by its name.
    With none, a person signs in through the browser."""
    named = {k if k in ("username", "password") else "acl." + k: str(v) for k, v in acl.items() if v is not None}
    try:
        return _dbapi.connect(**driver(), autocommit=autocommit, db_kwargs={"uri": uri, **named, **(options or {})})
    except _dbapi.Error as error:
        raise typed(error) from None
