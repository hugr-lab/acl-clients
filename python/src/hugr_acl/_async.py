from __future__ import annotations

import asyncio
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager

from ._errors import PoolClosed, PoolTimeout
from ._pool import Connection, Pool, Stat


class AsyncConnection:
    """A lease of an `AsyncPool`: its statements run one after another, on a thread of the pool."""

    def __init__(self, pool: "AsyncPool", lease: Connection):
        self._pool, self._lease = pool, lease
        self._one = asyncio.Lock()
        self._ending = None  # a cancelled statement, until the session is free of it

    async def _run(self, work_on):
        async with self._one:
            await self._ended()
            cursor = None

            def work():
                nonlocal cursor
                cursor = self._lease.cursor()
                try:
                    return work_on(cursor)
                finally:
                    cursor.close()

            async def end():
                while not running.done():
                    if cursor is not None:
                        try:
                            cursor.adbc_cancel()
                        except Exception:  # noqa: BLE001 - it ended meanwhile
                            pass
                    await asyncio.wait([running], timeout=0.1)
                running.exception()

            running = self._pool._call(work)
            try:
                return await asyncio.shield(running)
            except asyncio.CancelledError:
                self._ending = self._pool._task(end())
                raise

    async def _ended(self):
        if self._ending is not None:
            await asyncio.shield(self._ending)

    async def fetch_arrow(self, sql: str, parameters=None):
        """The result as a `pyarrow.Table`."""
        return await self._run(lambda cursor: cursor.execute(sql, parameters).fetch_arrow_table())

    async def fetch_all(self, sql: str, parameters=None) -> list[tuple]:
        return await self._run(lambda cursor: cursor.execute(sql, parameters).fetchall())

    async def execute(self, sql: str, parameters=None) -> int:
        """Runs a statement; the rows it changed, -1 when the node does not say."""
        def update(cursor):
            cursor.executemany(sql, [parameters] if parameters else None)
            return cursor.rowcount
        return await self._run(update)


class AsyncPool:
    """`Pool` for asyncio: the driver's calls run on threads of the pool's own, and a cancelled task cancels its
    statement. Takes `Pool`'s arguments; `await open()` it, or use it in an `async with`."""

    def __init__(self, uri: str, **config):
        self._uri, self._config = uri, config
        self._size = config.get("max_size", 4)
        self._timeout = config.get("timeout", 30.0)
        self._pool: Pool | None = None
        self._threads: ThreadPoolExecutor | None = None
        self._seats: asyncio.Semaphore | None = None
        self._tasks: set[asyncio.Task] = set()

    def _call(self, work) -> asyncio.Future:
        return asyncio.get_running_loop().run_in_executor(self._threads, work)

    def _task(self, work) -> asyncio.Task:
        """What a cancelled caller must not cut short, however often it is cancelled."""
        task = asyncio.ensure_future(work)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        return task

    async def open(self) -> "AsyncPool":
        if self._pool is None:
            self._threads = ThreadPoolExecutor(self._size + 1, thread_name_prefix="hugr-acl")
            self._seats = asyncio.Semaphore(self._size)
            try:
                self._pool = await self._call(lambda: Pool(self._uri, **self._config))
            except BaseException:
                self._threads.shutdown(wait=False)
                raise
        return self

    @asynccontextmanager
    async def connection(self, act_as: str | Callable[[], str] | None = None, *, timeout: float | None = None):
        """A lease for an `async with`: the pool's own, or `act_as` a user."""
        pool, seats = self._pool, self._seats
        if pool is None:
            raise PoolClosed("the pool is not open: await pool.open(), or use it in an async with")
        timeout = self._timeout if timeout is None else timeout
        try:  # waited for here: a thread that waited would be one a release needs
            await asyncio.wait_for(seats.acquire(), timeout)
        except asyncio.TimeoutError:
            raise PoolTimeout(f"every session is leased (max_size {self._size}), waited {timeout} s") from None
        leasing = self._call(lambda: pool.acquire(act_as))
        connection = None

        async def give_back():
            try:
                if connection is not None:
                    await connection._ended()
                await asyncio.wait([leasing])
                if leasing.exception() is None:
                    await self._call(leasing.result().release)
            finally:
                seats.release()

        try:
            connection = AsyncConnection(self, await asyncio.shield(leasing))
            yield connection
        finally:
            await asyncio.shield(self._task(give_back()))

    def stat(self) -> Stat:
        return self._pool.stat() if self._pool else Stat(max=self._size)

    async def close(self) -> None:
        if self._pool is not None:
            pool, self._pool = self._pool, None
            await self._call(pool.close)  # the threads end with this object: a lease still out needs one

    async def __aenter__(self):
        return await self.open()

    async def __aexit__(self, *_):
        await self.close()
