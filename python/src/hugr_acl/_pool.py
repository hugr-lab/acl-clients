from __future__ import annotations

import base64
import binascii
import json
import re
import threading
import time
import warnings
from collections.abc import Callable
from contextlib import contextmanager
from dataclasses import dataclass, replace

import adbc_driver_manager
from adbc_driver_manager import dbapi as _dbapi

from . import dbapi
from ._auth import Exchange, Principal
from ._errors import PoolClosed, PoolTimeout, SessionLost, SessionStateRefused, UserTokenRefused, raising_typed, typed

_ACT_AS = "acl.act_as"

# A text of one statement that leaves the session as it was. Any other may open a transaction, set, attach or make a
# temp: unsure is yes, and costs a new session.
_STATELESS = re.compile(
    r"(?:\s|\(|--[^\r\n]*[\r\n]|/\*(?:[^*/]|\*+[^*/]|/+[^*/])*\*+/)*"
    r"(?:SELECT|FROM|WITH|VALUES|TABLE|INSERT|UPDATE|DELETE|MERGE|COPY|DESCRIBE|SUMMARIZE|SHOW|EXPLAIN)\b[^;]*[;\s]*",
    re.IGNORECASE)


@dataclass
class Stat:
    """What a pool has and has done."""
    total: int = 0
    idle: int = 0
    leased: int = 0
    max: int = 0
    acquires: int = 0
    acting_acquires: int = 0  # of them for a user
    waited_acquires: int = 0  # of them that waited for a lease to end
    wait_seconds: float = 0.0
    affinity_hits: int = 0  # for a user, on the session that served the user last
    opened: int = 0
    replaced: int = 0  # sessions discarded as lost


class _Session:
    def __init__(self, connection: _dbapi.Connection):
        self.connection = connection
        self.created = self.used = self.heard = time.monotonic()
        self.user = None  # whom it served last

    def act_as(self, token: str) -> None:
        self.connection.adbc_connection.set_options(**{_ACT_AS: token})

    def touch(self) -> None:
        """Runs nothing: the node answers the session's options."""
        self.connection.adbc_connection.get_option("adbc.flight.sql.session.options")
        self.heard = time.monotonic()

    def close(self, wait: float = 5.0) -> None:
        """Ends the session; a node that does not answer is not waited for."""
        def end():
            try:
                self.connection.close()
            except Exception:  # noqa: BLE001 - a session that is gone needs no closing
                pass
        ending = threading.Thread(target=end, name="hugr-acl-close", daemon=True)
        ending.start()
        ending.join(wait)


def _user_of(token: str):
    """(issuer, subject) of a token, unverified - the node verifies it; None when it is no JWT."""
    parts = token.split(".")
    if len(parts) != 3:
        return None
    try:
        payload = parts[1]
        claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    except (ValueError, binascii.Error):
        return None
    if not isinstance(claims, dict) or not claims.get("sub"):
        return None
    return str(claims.get("iss") or ("local" if parts[0] == "acl1" else "")), str(claims["sub"])


class Cursor(_dbapi.Cursor):
    """ADBC's PEP 249 cursor; its errors are typed, and each statement carries the lease's user."""

    def _note_lost(self):
        self.connection._note_lost()

    def _renew(self):
        self.connection._renew()

    def close(self):
        super().close()
        if self in self.connection._cursors:
            self.connection._cursors.remove(self)


def _typed_methods():
    for name in ("execute", "executemany", "executescript", "adbc_ingest", "adbc_prepare", "adbc_execute_schema",
                 "adbc_execute_partitions", "adbc_read_partition"):
        inner = getattr(_dbapi.Cursor, name)

        def call(self, *args, _inner=inner, _sql=name in ("execute", "executemany", "executescript", "adbc_prepare"),
                 **kwargs):
            text = (args[0] if args else kwargs.get("operation")) if _sql else None
            with self.connection._running(self, text, kwargs.get("temporary")):
                self._renew()
                return _inner(self, *args, **kwargs)
        call.__name__, call.__doc__ = name, inner.__doc__
        setattr(Cursor, name, raising_typed(call))
    for name in ("fetchone", "fetchmany", "fetchall", "fetchallarrow", "fetch_arrow", "fetch_arrow_table", "fetch_df",
                 "fetch_polars", "fetch_record_batch"):
        inner = getattr(_dbapi.Cursor, name)

        def fetch(self, *args, _inner=inner, **kwargs):
            with self.connection._running(self):
                return _inner(self, *args, **kwargs)
        fetch.__name__, fetch.__doc__ = name, inner.__doc__
        setattr(Cursor, name, raising_typed(fetch))


_typed_methods()


class Connection:
    """A lease: one session, exclusively, until `release` or the end of its `with`."""

    def __init__(self, pool: "Pool", session: _Session, act_as):
        self._pool, self._session, self._act_as = pool, session, act_as
        self._token = None
        self._cursors: list[Cursor] = []
        self._lost = self._changed = self._released = False
        self._calls: list[Cursor] = []  # running now
        self._mutex = threading.Lock()

    # what adbc's Cursor asks of its connection
    @property
    def _conn(self):
        return self._session.connection._conn

    @property
    def _backend(self):
        return self._session.connection._backend

    def _note_lost(self):
        self._lost = True

    def _check(self):
        if self._released:
            raise PoolClosed("the lease was released")

    @contextmanager
    def _running(self, cursor, text=None, temporary=False):
        """One call of a cursor. A lease released meanwhile cancels it, and it gives the session up on its way out."""
        with self._mutex:
            self._check()
            self._calls.append(cursor)
        if isinstance(text, bytes):
            text = text.decode(errors="replace")
        if self._act_as is None and (temporary or isinstance(text, str) and not _STATELESS.fullmatch(text)):
            self._changed = True
        try:
            yield
        finally:
            with self._mutex:
                self._calls.remove(cursor)
                last = self._released and not self._calls
            if last:
                self._give_back()

    def _renew(self):
        """A callable `act_as` is asked before each statement: a lease may outlive a token."""
        self._check()
        if self._act_as is None:
            return
        token = self._act_as() if callable(self._act_as) else self._act_as
        if not token:
            raise UserTokenRefused("the user's token is empty",
                                   status_code=adbc_driver_manager.AdbcStatusCode.UNAUTHENTICATED)
        if token != self._token:
            self._session.act_as(token)
            self._token = token

    @raising_typed
    def cursor(self, *, adbc_stmt_kwargs=None) -> Cursor:
        self._check()
        cursor = Cursor(self, adbc_stmt_kwargs, dbapi_backend=self._backend)
        self._cursors.append(cursor)
        return cursor

    def execute(self, operation, parameters=None) -> Cursor:
        """A new cursor with the statement run."""
        cursor = self.cursor()
        cursor.execute(operation, parameters)
        return cursor

    @raising_typed
    def set_session_options(self, **options) -> None:
        """ADBC options of the session. A lease acting for a user has none; a session so changed ends with the lease."""
        self._check()
        if self._act_as is not None:
            raise SessionStateRefused("the session is the pool's: a lease acting for a user changes no option of it",
                                      status_code=adbc_driver_manager.AdbcStatusCode.INVALID_STATE)
        self._changed = True
        self._session.connection.adbc_connection.set_options(**options)

    def commit(self):
        raise SessionStateRefused("a lease commits every statement by itself",
                                  status_code=adbc_driver_manager.AdbcStatusCode.INVALID_STATE)

    rollback = commit

    def release(self) -> None:
        """Ends what the lease left open, takes the user off the session and gives it back. Twice is once."""
        with self._mutex:
            if self._released:
                return
            self._released = True
            running = list(self._calls)
            self._changed |= bool(running)
        if not running:
            self._give_back()
        for cursor in running:
            try:
                cursor.adbc_cancel()
            except Exception:  # noqa: BLE001 - it ends by itself then
                pass

    def _give_back(self) -> None:
        healthy = not self._changed
        for cursor in list(self._cursors):  # under the user's token: a prepared statement is the user's to close
            try:
                cursor.close()
            except Exception as error:  # noqa: BLE001
                self._lost |= isinstance(typed(error), SessionLost)
                healthy = False
        self._cursors.clear()
        if self._token is not None:
            try:
                self._session.act_as("")
            except Exception:  # noqa: BLE001 - never handed on with a user it may still carry
                healthy = False
        self._pool._put(self._session, healthy and not self._lost, self._lost)

    close = release

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.release()

    def __del__(self):
        if not getattr(self, "_released", True):
            warnings.warn("a lease was not released", ResourceWarning, stacklevel=2)
            self.release()


class Pool:
    """N durable sessions of the service's principal; thread-safe.

    `principal` is who the pool signs in as (`workload`, `client_credentials`, `native_user`), `user_tokens` an
    `exchange(...)` when users' tokens are not the platform's. Opening it signs in, so what is wrong with the
    configuration is this constructor's error.
    """

    def __init__(self, uri: str, *, principal: Principal, user_tokens: Exchange | None = None, issuer: str | None = None,
                 ca_file=None, skip_verify: bool = False, min_size: int = 0, max_size: int = 4, affinity: bool = True,
                 timeout: float | None = 30.0, health_check_period: float = 300.0, max_lifetime: float = 3600.0,
                 max_idle: float = 1800.0, options: dict | None = None):
        if not isinstance(principal, Principal):
            raise TypeError("principal is workload(...), client_credentials(...) or native_user(...)")
        if not 0 <= min_size <= max_size or max_size < 1:
            raise ValueError(f"min_size {min_size} and max_size {max_size}: 0 <= min_size <= max_size, max_size >= 1")
        self._uri = uri
        self._options = {**principal.options, **(options or {})}
        if user_tokens is not None:
            self._options.update(user_tokens.options)
        if issuer:
            self._options["acl.issuer"] = issuer
        if ca_file:
            self._options["acl.ca_file"] = str(ca_file)
        if skip_verify:
            self._options["adbc.flight.sql.client_option.tls_skip_verify"] = "true"
        self._min, self._max, self._affinity, self._timeout = min_size, max_size, affinity, timeout
        self._period, self._lifetime, self._idle_time = health_check_period, max_lifetime, max_idle
        self._lock = threading.Condition()
        self._idle: list[_Session] = []  # the least recently used first
        self._busy = 0  # leased, being opened or checked
        self._suspect = 0.0  # when a session was last lost: an idle one not heard of since is asked first
        self._closed = False
        self._stat = Stat(max=max_size)
        self._idle.append(self._open())
        self._stop = threading.Event()
        self._keeper = threading.Thread(target=self._keep, name="hugr-acl-pool", daemon=True)
        self._keeper.start()

    def _open(self) -> _Session:
        session = _Session(dbapi.connect(self._uri, options=self._options, autocommit=True))
        with self._lock:
            self._stat.opened += 1
        return session

    @contextmanager
    def connection(self, act_as: str | Callable[[], str] | None = None, *, timeout: float | None = None):
        """A lease for a `with`: the pool's own principal's, or - `act_as`, the user's token or a callable that
        answers it - the user's."""
        lease = self.acquire(act_as, timeout=timeout)
        try:
            yield lease
        finally:
            lease.release()

    def acquire(self, act_as: str | Callable[[], str] | None = None, *, timeout: float | None = None) -> Connection:
        """A lease to `release()` by hand; `connection()` does it itself."""
        token = act_as() if callable(act_as) else act_as
        if act_as is not None and not token:
            raise UserTokenRefused("the user's token is empty",
                                   status_code=adbc_driver_manager.AdbcStatusCode.UNAUTHENTICATED)
        user = _user_of(token) if token else None
        timeout = self._timeout if timeout is None else timeout
        started = time.monotonic()
        with self._lock:
            waited = self._busy >= self._max and not self._closed
            if not self._lock.wait_for(lambda: self._closed or self._busy < self._max, timeout):
                raise PoolTimeout(f"every session is leased (max_size {self._max}), waited {timeout} s")
            if self._closed:
                raise PoolClosed("the pool is closed")
            self._busy += 1
        try:
            session, hit = self._take(user)
        except BaseException:
            self._free()
            raise
        lease = Connection(self, session, act_as)
        session.user = user
        try:
            lease._renew()
        except BaseException:
            lease.release()
            raise
        with self._lock:
            self._stat.acquires += 1
            if act_as is not None:
                self._stat.acting_acquires += 1
                self._stat.affinity_hits += hit
            if waited:
                self._stat.waited_acquires += 1
                self._stat.wait_seconds += time.monotonic() - started
        return lease

    def _free(self) -> None:
        with self._lock:
            self._busy -= 1
            self._lock.notify()

    def _take(self, user) -> tuple[_Session, bool]:
        """An idle session, or a new one; the caller is counted busy."""
        while True:
            with self._lock:
                if self._closed:
                    raise PoolClosed("the pool is closed")
                if not self._idle:
                    break
                at, hit = 0, False  # the least recently used: the others may still be some other user's
                if self._affinity and user is not None:
                    for i in range(len(self._idle) - 1, -1, -1):
                        if self._idle[i].user == user:
                            at, hit = i, True
                            break
                session = self._idle.pop(at)
                suspect = session.heard <= self._suspect  # the same tick of a coarse clock (Windows): not known
            if not suspect:
                return session, hit
            try:
                session.touch()
                return session, hit
            except Exception:  # noqa: BLE001 - it is replaced, whatever ended it
                self._discard(session, True)
        return self._open(), False

    def _put(self, session: _Session, healthy: bool, lost: bool) -> None:
        now = time.monotonic()
        if not lost:
            session.used = session.heard = now
        with self._lock:
            keep = healthy and not self._closed and now - session.created < self._lifetime
            if keep:
                self._idle.append(session)
        if not keep:
            self._discard(session, lost)
        self._free()

    def _discard(self, session: _Session, lost: bool) -> None:
        with self._lock:
            if lost:
                self._stat.replaced += 1
                self._suspect = time.monotonic()
        session.close(0 if lost else 5.0)

    def _keep(self) -> None:
        while not self._stop.wait(min(self._period, self._lifetime, self._idle_time) / 2):
            self._check()

    def _check(self) -> None:
        """Closes what is old or too many, touches what is idle, opens what min_size lacks."""
        now = time.monotonic()
        old, quiet, kept = [], [], []
        with self._lock:
            total = len(self._idle) + self._busy
            for session in self._idle:
                spare = total - len(old) > self._min
                if now - session.created >= self._lifetime or spare and now - session.used >= self._idle_time:
                    old.append(session)
                elif now - session.heard >= self._period / 2 and self._busy < self._max:
                    self._busy += 1  # checked as a lease is
                    quiet.append(session)
                else:
                    kept.append(session)
            self._idle = kept
        for session in old:
            self._discard(session, False)
        for session in quiet:
            try:
                session.touch()
            except Exception:  # noqa: BLE001
                self._discard(session, True)
            else:
                with self._lock:
                    back = not self._closed
                    if back:
                        self._idle.insert(0, session)
                if not back:
                    self._discard(session, False)
            self._free()
        while not self._stop.is_set():
            with self._lock:
                if self._closed or len(self._idle) + self._busy >= self._min:
                    return
                self._busy += 1
            try:
                session = self._open()
            except Exception:  # noqa: BLE001 - the next check tries again
                self._free()
                return
            self._put(session, True, False)

    def stat(self) -> Stat:
        with self._lock:
            return replace(self._stat, idle=len(self._idle), leased=self._busy, total=len(self._idle) + self._busy)

    def close(self) -> None:
        """Ends the idle sessions; a leased one ends at its release."""
        with self._lock:
            if self._closed:
                return
            self._closed = True
            idle, self._idle = self._idle, []
            self._lock.notify_all()
        self._stop.set()
        for session in idle:
            session.close()
        if threading.current_thread() is not self._keeper:
            self._keeper.join(timeout=5)

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()
