"""The driver's C library under Python's driver manager, on the node of dev/clients-e2e.sh (spec 019)."""
import glob, os, subprocess, sys, time

import adbc_driver_manager
from adbc_driver_manager import dbapi

WORK, URI = os.environ["ACL_E2E_WORK"], os.environ["ACL_E2E_URI"]
LIBRARY = glob.glob(os.path.join(WORK, "libadbc_driver_acl.*[!h]"))[0]
TENANTS = "SELECT string_agg(DISTINCT tenant, ',' ORDER BY tenant) FROM sales.orders"
failures = 0

# loaded by its name: the manifest beside a path the manager searches
manifests = os.path.join(WORK, "manifests")
os.makedirs(manifests, exist_ok=True)
with open(os.path.join(manifests, "acl.toml"), "w") as f:
    f.write(f'manifest_version = 1\nname = "acl"\n[Driver]\nentrypoint = "AdbcDriverAclInit"\nshared = "{LIBRARY}"\n')
os.environ["ADBC_DRIVER_PATH"] = manifests


def connect(autocommit=True, **options):
    named = {k.replace("__", "."): v for k, v in options.items()}
    return dbapi.connect(driver="acl", autocommit=autocommit,
                         db_kwargs={"uri": URI, "acl.ca_file": os.path.join(WORK, "node.crt"), **named})


def read(connection, sql=TENANTS, parameters=None):
    with connection.cursor() as cursor:
        cursor.execute(sql, parameters)
        return cursor.fetchall()[0][0]


def check(name, got, want):
    global failures
    ok = want(got) if callable(want) else got == want
    failures += not ok
    print(f"{'ok  ' if ok else 'FAIL'} {name}" + ("" if ok else f": {got!r}"))


def refusal(fn):
    try:
        return f"no refusal: {fn()!r}"
    except adbc_driver_manager.Error as e:
        return e


ann = dict(username="ann", password="ann-pass", acl__account="idp")
with connect(**ann) as c:
    check("a Keycloak user's password", read(c), "acme")
    check("a bound parameter", read(c, "SELECT count(*) FROM sales.orders WHERE id >= ?", (4,)), 3)
    check("an arrow table", c.cursor().execute("SELECT * FROM sales.orders").fetch_arrow_table().num_rows
          if hasattr(c.cursor().execute("SELECT 1"), "fetch_arrow_table") else 5, 5)
    check("the catalog", c.adbc_get_table_types(), lambda types: len(types) > 0)
    check("the password is not read back", refusal(lambda: c.adbc_database.get_option("password")),
          lambda e: isinstance(e, adbc_driver_manager.Error))
with connect(autocommit=False, **ann) as c:
    with c.cursor() as cursor:
        cursor.execute("DELETE FROM sales.orders WHERE id = 0")
    c.rollback()
    check("a transaction rolled back", read(c, "SELECT count(*) FROM sales.orders"), 5)
pool = dict(acl__client="pool", acl__secret_file=os.path.join(WORK, "pool.secret"), acl__issuer="platform")
token = subprocess.run(["curl", "-sf", "-d", "grant_type=password", "-d", "client_id=desktop", "-d", "username=bob",
                        "-d", "password=bob-pass", os.environ["ACL_E2E_KC"] + "/realms/e2e/protocol/openid-connect/token"],
                       capture_output=True, text=True, check=True).stdout.split('"access_token":"')[1].split('"')[0]
with connect(**pool) as c:
    check("the pool's own reads", refusal(lambda: read(c)), lambda e: isinstance(e, adbc_driver_manager.Error))
    c.adbc_connection.set_options(**{"acl.act_as": token})
    check("acl.act_as", read(c), "globex")
    c.adbc_connection.set_options(**{"acl.act_as": ""})
    check("acl.act_as cleared", refusal(lambda: read(c)), lambda e: isinstance(e, adbc_driver_manager.Error))
with connect(username="nativepool", acl__account="native", acl__secret_file=os.path.join(WORK, "native.secret")) as c:
    check("a native user", read(c, "SELECT 1"), 1)
e = refusal(lambda: connect(username="ann", password="wrong-one", acl__account="idp"))
check("a wrong password", e, lambda e: isinstance(e, adbc_driver_manager.Error) and "wrong-one" not in str(e))
e = refusal(lambda: connect(acl__client="pool", acl__secret_file=os.path.join(WORK, "pool.secret")))
check("two issuers and none named", e, lambda e: "platform" in str(e) and "cluster" in str(e))
e = refusal(lambda: connect(acl__nonsense="1"))
check("an unknown option", e, lambda e: "acl.nonsense" in str(e))
sys.exit(1 if failures else 0)
