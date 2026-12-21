"""What a call's error is. Each class is also the ADBC (PEP 249) class the driver raised."""
from __future__ import annotations

import functools
import re

import adbc_driver_manager as adbc

_Status = adbc.AdbcStatusCode
_GRPC = re.compile(r"\((\w+); \w+\)(?:\. Vendor code: \d+)?$")  # the call's own code, which ends the driver's text


class Error(Exception):
    """An error this package gives a meaning to."""


class ActAsRefused(Error, adbc.ProgrammingError):
    """The pool may not act for this user: none of the user's roles, or an administering one."""


class UserTokenRefused(Error, adbc.ProgrammingError):
    """The user's token is refused: expired, or of an issuer or client the node does not trust."""


class ExchangeRefused(Error, adbc.ProgrammingError):
    """The identity provider refused to exchange the user's token."""


class IdPNotChosen(Error, adbc.ProgrammingError):
    """The node offers several identity providers, or none, and `issuer` names none."""


class SessionStateRefused(Error, adbc.ProgrammingError):
    """A lease acting for a user runs no transaction and changes no session option: the session is the pool's."""


class SessionLost(Error, adbc.OperationalError):
    """The session is gone and was discarded; whether the statement ran is not known."""


class NodeDraining(SessionLost):
    """The node is draining; the next lease opens a session elsewhere."""


class PoolClosed(Error):
    """The pool is closed, or the lease was released."""


class PoolTimeout(Error, TimeoutError):
    """Every session is leased."""


def _kind(message: str, status):
    grpc = _GRPC.search(message)
    if grpc and grpc[1] == "Unavailable":
        return NodeDraining if "draining" in message else SessionLost
    if "no longer usable - reconnect" in message:
        return SessionLost
    if "acl: act_as - " in message and ("statement run for a user" in message or "pool session" in message):
        return SessionStateRefused  # a transaction, SET, USE under a user
    if status == _Status.UNAUTHORIZED:
        if "act_as: the user's token is refused" in message:
            return UserTokenRefused
        return ActAsRefused if "acl: act_as" in message else None
    if status == _Status.UNAUTHENTICATED:
        if "the identity provider refused the token exchange" in message:
            return ExchangeRefused
        return UserTokenRefused if "the token has expired: the user's" in message else None
    if status == _Status.INVALID_ARGUMENT and re.search(r"\[acl\] the node offers (no|several) ", message):
        return IdPNotChosen
    if status == _Status.INVALID_STATE and "a connection acting for a user runs no transaction" in message:
        return SessionStateRefused
    return None


def typed(error: BaseException) -> BaseException:
    """The error with its meaning; the driver's own when it has none here."""
    if isinstance(error, Error):
        return error
    kind = _kind(str(error), getattr(error, "status_code", None))
    if kind is None:
        return error
    status = getattr(error, "status_code", adbc.AdbcStatusCode.IO)
    return kind(str(error), status_code=status, vendor_code=getattr(error, "vendor_code", None),
                sqlstate=getattr(error, "sqlstate", None))


def raising_typed(method):
    """A cursor's or connection's method whose errors are typed, and whose lost session the lease remembers."""
    @functools.wraps(method)
    def call(self, *args, **kwargs):
        try:
            return method(self, *args, **kwargs)
        except StopIteration:
            raise
        except Exception as error:
            meant = typed(error)
            if isinstance(meant, SessionLost):
                self._note_lost()
            if meant is error:
                raise
            raise meant from None  # the driver's error says nothing more
    return call
