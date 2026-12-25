"""hugr-policy on the node of dev/policy-e2e.sh (spec 020): the command as a pipeline runs it."""
import json
import os
import pathlib
import subprocess
import sys

from hugr_acl import dbapi

WORK, URI = pathlib.Path(os.environ["ACL_E2E_WORK"]), os.environ["HUGR_POLICY_NODE"]
REPO = WORK / "repo"
failures = 0


def signed(who):
    return {"acl.flow": "password", "acl.account": "native", "username": who,
            "acl.secret_file": str(WORK / f"{who}.secret"), "acl.ca_file": str(WORK / "node.crt")}


def run(who, command, *more, at=REPO):
    options = [part for key, value in signed(who).items() for part in ("--option", f"{key}={value}")] if who else []
    ran = subprocess.run([sys.executable, "-m", "hugr_acl.policy", command, *more, *options], cwd=at, text=True,
                         capture_output=True, check=False)
    return ran.returncode, ran.stdout + ran.stderr


def sql(who, text):
    with dbapi.connect(URI, options=signed(who), autocommit=True) as connection, connection.cursor() as cursor:
        cursor.execute(text)
        return cursor.fetchall()


def write(name, text):
    path = REPO / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def check(name, got, code, *texts):
    global failures
    ok = got[0] == code and all(text in got[1] for text in texts)
    failures += not ok
    print(f"{'ok  ' if ok else 'FAIL'} {name}" + ("" if ok else f": exit {got[0]}, wanted {code} and {texts}\n{got[1]}"))


write("hugr-policy.yml", "repository: corp/sales\nsets:\n  model: model/**\n  access: access/**\n")
write("model/orders.sql", "CREATE VIRTUAL TABLE sales.orders AS memory.main.orders\n    COMMENT 'the orders; ''all'' of them';\n")
write("model/copy.yaml", "kind: table\ncatalog: sales\nname: copy\nsource: memory.main.orders\ncomment: a copy\n"
                         "columns:\n  - {name: id}\n  - {name: 'no', expr: amount}\n")
write("access/analyst.sql", "CREATE ROLE analyst;\nGRANT CATALOG sales TO ROLE analyst WITH (select);\n"
                            "GRANT TABLE sales.orders TO ROLE analyst WITH (select) MASK (customer AS 'x');\n")

check("the files alone", run(None, "check"), 0, "model: 2 files, 2 entries", "access: 1 files, 1 entries")
check("a plan", run("checker", "plan", "--out", "../plan.json"), 2, "+ create  table sales.orders [model]",
      "+ create  role analyst [access]")
check("a right to plan writes nothing", run("checker", "sync"), 1, "hugr-policy:")
check("the plan that was read is synced", run("syncer", "sync", "--plan-file", "../plan.json"), 0, "Synced")
check("again: no difference", run("checker", "plan"), 0, "No difference.")
check("... and a sync writes nothing", run("syncer", "sync"), 0, "No difference.")

sql("owner", "GRANT TABLE sales.orders TO ROLE analyst WITH (select)")
check("a change by hand", run("checker", "plan"), 2, "~ change", "by hand")
check("... whose text --public leaves out", run("checker", "plan", "--public", "--format", "markdown"), 2, "by hand")
check("the files win", run("syncer", "sync"), 0, "Synced")

(REPO / "model/copy.yaml").unlink()
check("a removal", run("checker", "plan", "--out", "../plan.json"), 2, "- remove  table sales.copy")
check("... needs its plan", run("syncer", "sync"), 1, "PLAN")
sql("owner", "GRANT TABLE sales.orders TO ROLE analyst WITH (select)")
check("... and a stale one is refused", run("syncer", "sync", "--plan-file", "../plan.json"), 1, "hugr-policy:")
run("checker", "plan", "--out", "../plan.json")
check("... the new one goes", run("syncer", "sync", "--plan-file", "../plan.json"), 0, "- remove  table sales.copy")

write("access/more.sql", "GRANT TABLE sales.orders TO ROLE analyst\n    WITH (select) MASK (custmer AS 'x');\n")
check("a refusal names the file", run("checker", "plan"), 1, "access/more.sql")
(REPO / "access/more.sql").unlink()
write("hugr-policy.yml", (REPO / "hugr-policy.yml").read_text().replace("corp/sales", "corp/fork"))
check("another repository", run("syncer", "sync"), 1, "corp/sales")
write("hugr-policy.yml", (REPO / "hugr-policy.yml").read_text().replace("corp/fork", "corp/sales"))

for form in ("sql", "json"):
    out = WORK / f"export-{form}"
    for name in ("model", "access"):
        check(f"export {name} as {form}", run("syncer", "export", "--set", name, "--form", form, "--to", str(out / name)),
              0, "written to")
    (out / "hugr-policy.yml").write_text((REPO / "hugr-policy.yml").read_text())
    # the catalog was made by hand and is in no file: the set may hold it, so the export has it, and it is adopted as it is
    check(f"... plans as no difference ({form})", run("checker", "plan", at=out), 2, "= adopt   catalog sales", "1 to adopt.")

check("a set is emptied by its name", run("checker", "plan", "--empty", "access", "--format", "json"), 2, '"remove"')
wide = [{"kind": "table", "catalog": "sales", "name": f"wide{i}", "source": "memory.main.orders", "comment": "x" * 8000}
        for i in range(500)]  # 4 MB
write("model/wide.json", json.dumps(wide))
check("a large repository in one statement", run("checker", "plan", "--format", "markdown"), 2, "and 200 more")
sys.exit(1 if failures else 0)
