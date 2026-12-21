"""hugr_acl's pools on the node of dev/clients-e2e.sh (spec 018)."""
import asyncio, json, os, sys, time, urllib.parse, urllib.request

import hugr_acl
from hugr_acl import (assertion, client_credentials, exchange, native_user, secret_file, token_file, workload)

WORK, URI, KC = os.environ["ACL_E2E_WORK"], os.environ["ACL_E2E_URI"], os.environ["ACL_E2E_KC"]
TENANTS = "SELECT string_agg(DISTINCT tenant, ',' ORDER BY tenant) AS t FROM sales.orders"
LONG = "SELECT count(*) FROM sales.big a, sales.big b WHERE a.id + b.id = 7"
failures = 0


def work(name):
    return os.path.join(WORK, name)


def check(name, got, want):
    global failures
    ok = want(got) if callable(want) else got == want
    failures += not ok
    print(f"{'ok  ' if ok else 'FAIL'} {name}" + ("" if ok else f": {got!r}"))


def grant(realm, **form):
    data = urllib.parse.urlencode(form).encode()
    with urllib.request.urlopen(f"{KC}/realms/{realm}/protocol/openid-connect/token", data, timeout=20) as answer:
        return json.load(answer)["access_token"]


def user(name, client="desktop"):
    return grant("e2e", grant_type="password", client_id=client, username=name, password=f"{name}-pass", scope="openid")


def pod(audience):
    """The workload's token where the kubelet would write it."""
    with open(work("workload.secret")) as f:
        token = grant("cluster", grant_type="client_credentials", client_id="workload", client_secret=f.read(),
                      scope=audience)
    path = work(f"{audience}.jwt")
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        f.write(token)
    return token_file(path)


def pool(principal, **config):
    return hugr_acl.Pool(URI, principal=principal, issuer="platform", ca_file=work("node.crt"), **{"max_size": 2, **config})


def refusal(fn):
    try:
        return f"no refusal: {fn()!r}"
    except Exception as e:  # noqa: BLE001 - the check is of its type
        return e


ann, bob = user("ann"), user("bob")
service = client_credentials("pool", secret_file(work("pool.secret")))
federated = client_credentials("pool-federated", assertion(pod("for-idp")))
for name, principal in {"a workload": workload(pod("for-node")), "client credentials": service,
                        "a client's assertion": federated,
                        "a native user": native_user("nativepool", secret_file(work("native.secret")))}.items():
    with pool(principal) as p:
        read = []
        for token in (ann, bob, ann):
            with p.connection(act_as=token) as c:
                read.append(c.execute(TENANTS).fetchone()[0])
        check(name, read, ["acme", "globex", "acme"])
for name, principal, how in (("the pool's client", service, {}),
                             ("a workload, no secret", workload(pod("for-node")),
                              {"client_id": "pool-federated", "auth": assertion(pod("for-idp"))})):
    with pool(principal, user_tokens=exchange("hugr", **how)) as p, p.connection(act_as=user("ann", "mcp-front")) as c:
        check("exchange: " + name, c.execute(TENANTS).fetchone()[0], "acme")
with pool(service, user_tokens=exchange("hugr")) as p, p.connection(act_as=ann) as c:
    check("an exchange refused", refusal(lambda: c.execute(TENANTS)), lambda e: isinstance(e, hugr_acl.ExchangeRefused))
check("two issuers and none named", refusal(lambda: hugr_acl.Pool(URI, principal=service, ca_file=work("node.crt"))),
      lambda e: isinstance(e, hugr_acl.IdPNotChosen) and "cluster" in str(e))

with pool(service) as p:
    with p.connection(act_as=ann) as c:
        with c.cursor() as cur:
            cur.execute("SELECT id, amount FROM sales.orders WHERE amount < ? AND ? IS NULL ORDER BY id", (50, None))
            check("parameters", cur.fetch_arrow_table().to_pydict(), {"id": [0, 2, 4], "amount": [0, 20, 40]})
            cur.execute("INSERT INTO sales.orders (id, tenant, amount) VALUES (?, ?, ?)", (900, "acme", 1))
            cur.executemany("DELETE FROM sales.orders WHERE id = ?", [(900,)])
            check("a write", cur.rowcount, 1)
            cur.execute("SELECT id, pad FROM sales.big")
            cur.fetchone()
        check("after an abandoned stream", c.execute(TENANTS).fetchone()[0], "acme")
        check("a temp table", refusal(lambda: c.execute("CREATE TEMP TABLE x AS SELECT 1")),
              lambda e: isinstance(e, Exception))
    with p.connection() as c:
        check("the pool's own lease", refusal(lambda: c.execute(TENANTS)),
              lambda e: isinstance(e, hugr_acl.dbapi.Error) and not isinstance(e, hugr_acl.Error))
    with p.connection(act_as=user("eve")) as c:
        check("a role the pool may not act for", refusal(lambda: c.execute("SELECT 1")),
              lambda e: isinstance(e, hugr_acl.ActAsRefused))
    with p.connection(act_as=ann[:-6] + "AAAAAA") as c:
        check("a forged token", refusal(lambda: c.execute("SELECT 1")),
              lambda e: isinstance(e, hugr_acl.UserTokenRefused) and ann[-60:-6] not in repr(e))
    with p.connection(act_as=ann) as c:
        c.execute("SELECT 1").fetchall()
    with open(work("admin"), "w") as admin:
        print("SELECT acl_session_kill(id) FROM (SELECT unnest(regexp_extract_all(acl_sessions(), "
              "'\"id\":\"([^\"]+)\"', 1)) AS id);", file=admin)
    time.sleep(0.5)

    def once():
        with p.connection(act_as=ann) as c:
            return c.execute(TENANTS).fetchone()[0]
    first = refusal(once)
    check("the first after a kill", first, lambda e: isinstance(e, hugr_acl.SessionLost) or e == "no refusal: 'acme'")
    check("the next", refusal(once), "no refusal: 'acme'")

with pool(client_credentials("pool-brief", secret_file(work("pool-brief.secret")))) as p:
    read = set()
    for _ in range(9):  # two lives of its token
        with p.connection(act_as=ann) as c:
            read.add(c.execute(TENANTS).fetchone()[0])
        time.sleep(1)
    check("the pool's bearer renewed", read, {"acme"})


async def many():
    async with hugr_acl.AsyncPool(URI, principal=service, issuer="platform", ca_file=work("node.crt"), max_size=4) as p:
        async def one(token, want):
            async with p.connection(act_as=token) as c:
                return (await c.fetch_arrow(TENANTS)).column(0).to_pylist() == [want]
        check("async: two users at once", await asyncio.gather(*[one(ann, "acme") if i % 2 else one(bob, "globex")
                                                                for i in range(60)]), all)
        async with p.connection(act_as=ann) as c:
            check("async: a write", (await c.execute("INSERT INTO sales.orders (id, tenant, amount) VALUES (?, 'acme', 1)",
                                                     (901,)), await c.execute("DELETE FROM sales.orders WHERE id = 901")),
                  (1, 1))
        check("async: sessions", p.stat().opened, lambda n: n <= 4)

        async def long():
            async with p.connection(act_as=ann) as c:
                await c.fetch_all(LONG)
        started = time.monotonic()
        try:
            await asyncio.wait_for(long(), 0.5)
        except asyncio.TimeoutError:
            pass
        check("async: a cancelled statement frees its session", (p.stat().leased, time.monotonic() - started),
              lambda got: got[0] == 0 and got[1] < 5)
asyncio.run(many())
sys.exit(1 if failures else 0)
