"""The pool over a fake of adbc's connection: leases, users, affinity, losses. The driver itself is tested in go/, and
both on a real node by dev/clients-e2e.sh."""
import asyncio
import base64
import json
import threading
import time
import types

import adbc_driver_manager as adbc
import pytest

import hugr_acl
from hugr_acl import _pool


def jwt(subject, issuer="idp"):
    claims = base64.urlsafe_b64encode(json.dumps({"iss": issuer, "sub": subject}).encode()).decode().rstrip("=")
    return f"e30.{claims}.sig"


class Node:
    """What the fake sessions run on."""

    def __init__(self):
        self.lock, self.opened, self.closed, self.ran, self.fail = threading.Lock(), 0, 0, [], None
        self.touched, self.hold = 0, threading.Event()

    def connect(self, uri, *, options=None, autocommit=False, **_):
        assert autocommit
        with self.lock:
            self.opened += 1
            return FakeConnection(self, self.opened, options)


class Raw:
    def __init__(self, node, number):
        self.node, self.number, self.user = node, number, ""

    def set_options(self, **options):
        for key, value in options.items():
            if key == "acl.act_as":
                self.user = value

    def get_option(self, _):
        self.node.touched += 1
        if self.node.fail:
            self.node.fail(self)


class FakeConnection:
    def __init__(self, node, number, options):
        self.options, self.adbc_connection, self._conn, self._backend = options, Raw(node, number), None, None
        self._conn = self.adbc_connection

    def close(self):
        with self._conn.node.lock:
            self._conn.node.closed += 1


class FakeCursor:
    def __init__(self, connection, *_args, **_kwargs):
        self.connection, self.rowcount, self.cancelled = connection, 1, threading.Event()

    def execute(self, sql, parameters=None):
        raw = self.connection._conn
        if raw.node.fail:
            raw.node.fail(raw)
        raw.node.ran.append((raw.number, raw.user, sql))
        if sql == "slow" and self.cancelled.wait(10):
            time.sleep(0.3)  # a node takes a while to hear it
            raw.node.ran.append((raw.number, raw.user, "ended"))
            raise adbc.OperationalError("cancelled", status_code=adbc.AdbcStatusCode.CANCELLED)
        return self

    def fetchall(self):
        return [(self.connection._conn.user,)]

    def adbc_cancel(self):
        self.cancelled.set()

    def close(self):
        raw = self.connection._conn
        raw.node.ran.append((raw.number, raw.user, "close"))


@pytest.fixture
def node(monkeypatch):
    node = Node()
    monkeypatch.setattr(_pool.dbapi, "connect", node.connect)
    cursor = type("Cursor", (FakeCursor,), {"_note_lost": _pool.Cursor._note_lost, "_renew": _pool.Cursor._renew})

    def execute(self, sql, parameters=None):
        with self.connection._running(self, sql):
            self._renew()
            return FakeCursor.execute(self, sql, parameters)

    def close(self):
        FakeCursor.close(self)
        if self in self.connection._cursors:
            self.connection._cursors.remove(self)
    cursor.execute, cursor.close = _pool.raising_typed(execute), close
    monkeypatch.setattr(_pool, "Cursor", cursor)
    return node


WHO = hugr_acl.workload(hugr_acl.token_file("/var/run/token"))


def pool(**config):
    return hugr_acl.Pool("grpc+tls://node:1", principal=WHO, **config)


def refusal(message, status, kind=adbc.ProgrammingError):
    return kind(message, status_code=adbc.AdbcStatusCode[status])


def test_a_lease_is_its_users(node):
    with pool() as p:
        for user in (jwt("ann"), jwt("bob")):
            with p.connection(act_as=user) as c:
                assert c.execute("q").fetchall() == [(user,)]
        with p.connection() as c:
            assert c.execute("SELECT q").fetchall() == [("",)]
        assert [u for _, u, sql in node.ran if sql == "close"] == [jwt("ann"), jwt("bob"), ""]
        assert node.opened == 1
        stat = p.stat()
        assert (stat.acquires, stat.acting_acquires, stat.leased, stat.total) == (3, 2, 0, 1)
    assert node.closed == 1


def test_a_callable_token_is_asked_before_each_statement(node):
    tokens = iter([jwt("ann"), jwt("ann"), jwt("ann") + "2", ""])
    with pool() as p, p.connection(act_as=lambda: next(tokens)) as c:
        c.execute("q")
        assert node.ran[-1][1] == jwt("ann") + "2"
        with pytest.raises(hugr_acl.UserTokenRefused):
            c.execute("q")


def test_an_empty_token_is_never_the_pools_own_lease(node):
    with pool() as p:
        for nobody in ("", lambda: ""):
            with pytest.raises(hugr_acl.UserTokenRefused):
                p.acquire(act_as=nobody)
        assert p.stat().leased == 0


def test_affinity(node):
    for affinity in (True, False):
        with pool(max_size=3, affinity=affinity) as p:
            leases = [p.acquire(act_as=jwt(u)) for u in "abc"]
            for lease in leases:
                lease.release()
            node.ran.clear()
            for _ in range(3):
                for u in "caab":
                    with p.connection(act_as=jwt(u)) as c:
                        c.execute("q")
            used = {}
            for number, user, sql in node.ran:
                used.setdefault(user, set()).add(number)
            assert all(len(v) == 1 for v in used.values()) == affinity


def test_a_released_lease_and_a_users_session(node):
    with pool() as p:
        with p.connection(act_as=jwt("ann")) as c:
            with pytest.raises(hugr_acl.SessionStateRefused):
                c.set_session_options(**{"adbc.connection.db_schema": "x"})
            with pytest.raises(hugr_acl.SessionStateRefused):
                c.commit()
        with pytest.raises(hugr_acl.PoolClosed):
            c.execute("q")
        c.release()
        with p.connection() as own:
            own.set_session_options(**{"adbc.connection.db_schema": "x"})
        with p.connection() as c:
            assert c._conn.number == 2, "a session with changed options was handed on"


def test_a_release_while_a_statement_runs(node):
    with pool(max_size=1) as p:
        ann = p.acquire(act_as=jwt("ann"))
        ended = []

        def run():
            try:
                ann.execute("slow")
            except Exception as error:  # noqa: BLE001
                ended.append(error)
        thread = threading.Thread(target=run)
        thread.start()
        while not node.ran:
            time.sleep(0.01)
        ann.release()  # a timeout's, in another thread
        with p.connection(act_as=jwt("bob")) as bob:
            assert bob._conn.number == 2, "a session was handed on under a running statement"
            bob.execute("q")
        thread.join()
        assert ended and p.stat().leased == 0
        assert {user for number, user, _ in node.ran if number == 1} == {jwt("ann")}


@pytest.mark.parametrize("sql, changes", [
    ("SELECT 1", False), ("  -- why\n/* a; b */ (select 1) ; ", False), ("INSERT INTO t VALUES (?)", False),
    ("BEGIN", True), ("SET threads = 1", True), ("CREATE TEMP TABLE t AS SELECT 1", True), ("USE x", True),
    ("SELECT 1; BEGIN", True), ("/* /* */ SELECT */ BEGIN", True), ("selection", True),
])
def test_a_session_changed_by_sql_ends_with_the_lease(node, sql, changes):
    with pool() as p:
        with p.connection() as own:
            own.execute(sql)
        with p.connection(act_as=jwt("ann")) as c:
            assert (c._conn.number == 2) == changes


def test_waiting(node):
    with pool(max_size=1) as p:
        held = p.acquire()
        with pytest.raises(hugr_acl.PoolTimeout):
            p.acquire(timeout=0.05)
        threading.Timer(0.05, held.release).start()
        with p.connection(timeout=5):
            assert p.stat().waited_acquires == 1
            waiting = []
            waiter = threading.Thread(target=lambda: waiting.append(pytest.raises(hugr_acl.PoolClosed, p.acquire)))
            waiter.start()
            time.sleep(0.05)
            p.close()
            waiter.join(5)
            assert waiting
    assert node.closed == 1


@pytest.mark.parametrize("one_tick", [False, True])
def test_a_lost_session_is_replaced_and_its_siblings_asked(node, monkeypatch, one_tick):
    if one_tick:  # Windows' clock steps by 15 ms: all of it happens at one time
        now = time.monotonic()
        monkeypatch.setattr(_pool, "time", types.SimpleNamespace(monotonic=lambda: now, time=time.time))
    with pool(max_size=3) as p:
        a, b = p.acquire(), p.acquire()
        b.release()

        def gone(raw):
            if raw.number <= 2:
                raise refusal("IO: [FlightSQL] acl: node is draining - not accepting new sessions (Unavailable; Prepare)",
                              "IO", adbc.OperationalError)
        node.fail = gone
        with pytest.raises(hugr_acl.NodeDraining) as caught:
            a.execute("q")
        assert isinstance(caught.value, hugr_acl.SessionLost) and isinstance(caught.value, adbc.OperationalError)
        a.release()
        with p.connection(act_as=jwt("ann")) as c:
            assert c.execute("q").fetchall() == [(jwt("ann"),)]
        assert (p.stat().replaced, p.stat().total) == (2, 1)


REFUSED = "UNAUTHORIZED: [FlightSQL] {}. Detail: Unauthorized (PermissionDenied; Prepare)"


@pytest.mark.parametrize("message, status, kind", [
    (REFUSED.format("acl: act_as: the user's token is refused"), "UNAUTHORIZED", hugr_acl.UserTokenRefused),
    (REFUSED.format("acl: act_as: this pool may act for none of the user's roles"), "UNAUTHORIZED",
     hugr_acl.ActAsRefused),
    ("UNAUTHENTICATED: [Acl] [FlightSQL] transport: per-RPC creds failed due to error: the identity provider refused the "
     "token exchange: access_denied (Unauthenticated; Prepare). Vendor code: 16", "UNAUTHENTICATED",
     hugr_acl.ExchangeRefused),
    ("UNAUTHENTICATED: per-RPC creds failed due to error: the token has expired: the user's (Unauthenticated; Prepare)",
     "UNAUTHENTICATED", hugr_acl.UserTokenRefused),
    ("INVALID_ARGUMENT: [acl] the node offers several identity providers, name one: a, b", "INVALID_ARGUMENT",
     hugr_acl.IdPNotChosen),
    (REFUSED.format("acl: no select on sales.orders"), "UNAUTHORIZED", adbc.ProgrammingError),
    ("INVALID_ARGUMENT: no table acl: act_as: the user's token is refused (Unavailable; x) (InvalidArgument; Prepare)",
     "INVALID_ARGUMENT", adbc.ProgrammingError),
])
def test_errors_are_typed(node, message, status, kind):
    with pool() as p, p.connection() as c:
        def fail(_):
            raise refusal(message, status)
        node.fail = fail
        with pytest.raises(adbc.ProgrammingError) as caught:
            c.execute("q")
        node.fail = None
        assert type(caught.value) is kind and str(caught.value) == message
        assert caught.value.status_code == adbc.AdbcStatusCode[status]
        assert p.stat().replaced == 0


def test_health(node):
    with pool(min_size=2, health_check_period=0.1, max_lifetime=0.6) as p:
        time.sleep(0.4)
        assert p.stat().total == 2 and node.touched >= 2
        time.sleep(0.8)
        assert node.opened >= 4 and p.stat().replaced == 0


def test_idle_sessions_above_the_minimum_close(node):
    with pool(min_size=1, max_size=3, max_idle=0.1) as p:
        for lease in [p.acquire() for _ in range(3)]:
            lease.release()
        time.sleep(0.4)
        assert p.stat().total == 1


def test_credentials_are_named_never_given():
    assert hugr_acl.client_credentials("mcp", hugr_acl.assertion(hugr_acl.token_file("/t"))).options == {
        "acl.flow": "workload", "acl.workload.use": "assertion", "acl.client": "mcp", "acl.workload.source": "file",
        "acl.workload.token_file": "/t"}
    assert hugr_acl.native_user("u", hugr_acl.secret_file("/p")).options == {
        "acl.flow": "password", "acl.account": "native", "username": "u", "acl.secret_file": "/p"}
    assert hugr_acl.exchange("hugr", auth=hugr_acl.secret_env("S"), params={"x": "1"}).options == {
        "acl.exchange.audience": "hugr", "acl.exchange.secret_env": "S", "acl.exchange.param.x": "1"}
    with pytest.raises(ValueError):
        hugr_acl.client_credentials("mcp", hugr_acl.gcp("hugr"))
    with pytest.raises(AttributeError):
        hugr_acl.client_credentials("mcp", "a-secret")


def test_async(node):
    async def main():
        async with hugr_acl.AsyncPool("grpc+tls://node:1", principal=WHO, max_size=2) as p:
            async def one(user):
                async with p.connection(act_as=user) as c:
                    return await c.fetch_all("q")
            users = [jwt(str(i)) for i in range(20)]
            assert await asyncio.gather(*map(one, users)) == [[(u,)] for u in users]
            assert node.opened <= 2
            # a cancelled task cancels its statement, and the session is free again
            started = time.monotonic()

            async def slow():
                async with p.connection(act_as=jwt("ann")) as c:
                    await c.fetch_all("slow")
            with pytest.raises(asyncio.TimeoutError):
                await asyncio.wait_for(slow(), 0.2)
            assert time.monotonic() - started < 3 and p.stat().leased == 0
            async with p.connection(), p.connection():
                with pytest.raises(hugr_acl.PoolTimeout):
                    async with p.connection(timeout=0.05):
                        pass
            assert await one(jwt("bob")) == [(jwt("bob"),)]
    asyncio.run(main())


def test_a_statement_cancelled_again_and_again(node):
    """anyio cancels at every await until its scope is left: a session is still not handed on while its statement runs."""
    async def main():
        async with hugr_acl.AsyncPool("grpc+tls://node:1", principal=WHO, max_size=1) as p:
            async def slow():
                async with p.connection(act_as=jwt("ann")) as c:
                    await c.fetch_all("slow")
            task = asyncio.ensure_future(slow())
            await asyncio.sleep(0.1)
            while not task.done():
                task.cancel()
                await asyncio.sleep(0)
            async with p.connection(act_as=jwt("bob")) as c:
                assert await c.fetch_all("q") == [(jwt("bob"),)]
            assert node.opened == 1
            ann = [sql for _, user, sql in node.ran if user == jwt("ann")]
            assert ann == ["slow", "ended", "close"], "the session was given back while its statement ran"
    asyncio.run(main())


def test_a_lease_outlives_its_pools_close(node):
    async def main():
        p = await hugr_acl.AsyncPool("grpc+tls://node:1", principal=WHO).open()
        async with p.connection() as c:
            await p.close()
            assert await c.fetch_all("q") == [("",)]
        assert node.closed == 1
        with pytest.raises(hugr_acl.PoolClosed):
            async with p.connection():
                pass
    asyncio.run(main())
