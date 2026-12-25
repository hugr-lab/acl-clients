"""examples/policy on the Gitea of dev/policy-gitea-e2e.sh: a pull request is planned, the merge synced (spec 020)."""
import base64
import json
import os
import pathlib
import secrets
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request

NODE, WORK = pathlib.Path(os.environ["ACL_E2E_NODE"]), pathlib.Path(os.environ["ACL_E2E_WORK"])
EXAMPLES = pathlib.Path(__file__).parent.parent / "examples/policy"
URL, NAME, PASSWORD = "http://localhost:32876", "keeper", secrets.token_hex(12)
failures = 0


def shell(*command, at=None, text=None):
    ran = subprocess.run(command, cwd=at, input=text, text=True, capture_output=True, check=False)
    if ran.returncode:
        raise SystemExit(f"{command[0]} {command[1]}: {ran.stdout}{ran.stderr}")
    return ran.stdout.strip()


def api(method, path, body=None):
    request = urllib.request.Request(f"{URL}/api/v1{path}", None if body is None else json.dumps(body).encode(),
                                     {"Content-Type": "application/json", "Authorization": "Basic " + base64.b64encode(
                                         f"{NAME}:{PASSWORD}".encode()).decode()}, method=method)
    try:
        with urllib.request.urlopen(request, timeout=30) as answer:
            said = answer.read()
            return json.loads(said) if said else None
    except urllib.error.HTTPError as error:
        raise SystemExit(f"{method} {path}: {error.code} {error.read().decode()}") from None


def check(name, ok, said=""):
    global failures
    failures += not ok
    print(f"{'ok  ' if ok else 'FAIL'} {name}" + ("" if ok else f": {said}"), flush=True)


def repository(name, folder):
    api("POST", "/user/repos", {"name": name, "private": True, "default_branch": "main"})
    where = WORK / name
    shutil.copytree(EXAMPLES / folder, where)
    shell("git", "init", "-q", "-b", "main", at=where)
    shell("git", "remote", "add", "origin", f"http://{NAME}:{PASSWORD}@localhost:32876/{NAME}/{name}.git", at=where)
    return where


def push(where, branch, message):
    shell("git", "add", "-A", at=where)
    shell("git", "-c", "user.name=keeper", "-c", "user.email=keeper@example.com", "commit", "-q", "-m", message, at=where)
    shell("git", "push", "-q", "origin", f"HEAD:refs/heads/{branch}", at=where)


def runner(role, name, who):
    token = api("POST", f"/repos/{NAME}/{name}/actions/runners/registration-token")["token"]
    certificate = "/home/runner/node.crt"
    options = "\n".join(("acl.flow=password", "acl.account=native", f"username={who}", f"acl.ca_file={certificate}",
                         "acl.secret_file=/home/runner/secret"))
    shell("docker", "create", "--name", f"policy-e2e-{role}", "--network", "policy-e2e", "--add-host",
          "host.docker.internal:host-gateway", "-e", "GITEA_INSTANCE_URL=http://policy-e2e-gitea:3000", "-e",
          f"GITEA_RUNNER_NAME={role}", "-e", f"GITEA_RUNNER_LABELS=hugr-policy-{role}:host", "-e",
          f"GITEA_RUNNER_REGISTRATION_TOKEN={token}", "-e", "HUGR_POLICY_NODE=grpc+tls://host.docker.internal:32874",
          "-e", f"HUGR_POLICY_OPTIONS={options}", "policy-e2e-runner")
    shell("docker", "cp", str(NODE / "node.crt"), f"policy-e2e-{role}:{certificate}")
    shell("docker", "cp", str(NODE / f"{who}.secret"), f"policy-e2e-{role}:/home/runner/secret")
    shell("docker", "start", f"policy-e2e-{role}")


def finished(name, runs):
    """The newest run's status once the repository has had this many of them, and its log."""
    for _ in range(90):
        said = api("GET", f"/repos/{NAME}/{name}/actions/runs")["workflow_runs"]
        if len(said) >= runs and said[0]["status"] == "completed":
            job = api("GET", f"/repos/{NAME}/{name}/actions/runs/{said[0]['id']}/jobs")["jobs"][0]["id"]
            request = urllib.request.Request(f"{URL}/api/v1/repos/{NAME}/{name}/actions/jobs/{job}/logs", headers={
                "Authorization": "Basic " + base64.b64encode(f"{NAME}:{PASSWORD}".encode()).decode()})
            with urllib.request.urlopen(request, timeout=30) as answer:
                return said[0]["conclusion"], answer.read().decode()
        time.sleep(1)
    return "none", f"no {runs} runs that ended"


def comments(number):
    return [comment["body"] for comment in api("GET", f"/repos/{NAME}/sales-policy/issues/{number}/comments")]


def dispatch(plan=""):
    api("POST", f"/repos/{NAME}/policy-deploy/actions/workflows/sync.yml/dispatches",
        {"ref": "main", "inputs": {"plan": plan}})


shell("docker", "exec", "policy-e2e-gitea", "gitea", "admin", "user", "create", "--admin", "--username", NAME,
      "--password", PASSWORD, "--email", "keeper@example.com", "--must-change-password=false")
policy = repository("sales-policy", "repository")
# this node's sets have shorter names than the example's
config = policy / "hugr-policy.yml"
config.write_text(config.read_text().replace("sales_model", "model").replace("sales_access", "access"))
orders, analyst = policy / "model/orders.sql", policy / "access/analyst.sql"
first = {path: path.read_text() for path in (orders, analyst)}
push(policy, "main", "the policy")
deploy = repository("policy-deploy", "policy-deploy")
push(deploy, "main", "the sync")
api("POST", f"/repos/{NAME}/policy-deploy/actions/variables/POLICY_REPOSITORY", {"value": f"{NAME}/sales-policy"})
reads = api("POST", f"/users/{NAME}/tokens", {"name": "reads", "scopes": ["read:repository"]})["sha1"]
api("PUT", f"/repos/{NAME}/policy-deploy/actions/secrets/POLICY_READ_TOKEN", {"data": reads})
runner("plan", "sales-policy", "checker")
runner("sync", "policy-deploy", "syncer")

dispatch()
ended, log = finished("policy-deploy", 1)
check("the protected branch is synced", ended == "success" and "Synced" in log, log[-1500:])

shell("git", "checkout", "-q", "-b", "without-orders", at=policy)
orders.write_text("CREATE VIRTUAL TABLE sales.invoices AS memory.main.orders COMMENT 'One row for each invoice';\n")
analyst.write_text(first[analyst].replace("sales.orders", "sales.invoices"))
push(policy, "without-orders", "invoices for orders")
api("POST", f"/repos/{NAME}/sales-policy/pulls", {"title": "invoices", "head": "without-orders", "base": "main"})
ended, log = finished("sales-policy", 1)
said = "".join(comments(1))
check("a pull request is planned", ended == "success", log[-1500:])
check("... and the plan is its comment", "remove" in said and "sales.orders" in said and "sales.invoices" in said, said)
check("... which wrote nothing", "Synced" not in log)

api("POST", f"/repos/{NAME}/sales-policy/pulls/1/merge", {"Do": "squash"})
dispatch()
ended, log = finished("policy-deploy", 2)
check("a removal does not go by itself", ended == "failure" and "- remove  table sales.orders" in log, log[-1500:])
plan = log.rsplit("Plan ", 1)[1].split(":")[0]
dispatch(plan)
ended, log = finished("policy-deploy", 3)
check("... and goes with the id that was read", ended == "success" and "Synced, policy version" in log, log[-1500:])

shell("git", "checkout", "-q", "-b", "misspelt", at=policy)
analyst.write_text(analyst.read_text().replace("customer AS", "custmer AS"))
push(policy, "misspelt", "a misspelt column")
api("POST", f"/repos/{NAME}/sales-policy/pulls", {"title": "misspelt", "head": "misspelt", "base": "main"})
ended, log = finished("sales-policy", 2)
check("a refusal fails the pull request's job", ended == "failure", log[-1500:])
check("... and its comment says why", "custmer" in "".join(comments(2)), comments(2))
sys.exit(1 if failures else 0)
