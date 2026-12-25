# A policy kept in files

`hugr-policy` compares a repository's files with a node's policy and writes the difference. It is a command of the Python
package:

```sh
pip install "hugr-acl[policy]"
```

It needs a node with policy sets (duckdb-acl spec 239). Nobody has to keep a policy in files: what is written by hand on
the node or in the console stays as it is, and a repository may hold one catalog and nothing else.

## The repository

```
hugr-policy.yml
model/orders.sql
access/analyst.sql
```

```yaml
# hugr-policy.yml
repository: corp/sales-policy   # optional: kept with the sets, so another repository cannot sync them by mistake
sets:
  sales_model: model/**
  sales_access: [access/**, roles/*.sql]
```

A set is made on the node, by whoever holds the `policy` bundle. It says there, not here, what the files may hold:

```sql
ACL ADMIN CREATE POLICY SET sales_model  CONTAINS (objects) IN (CATALOG sales);
ACL ADMIN CREATE POLICY SET sales_access CONTAINS (roles, grants) IN (CATALOG sales);
```

A file is management SQL (`.sql`) or entries (`.json`, `.yaml`). The node reads the SQL with its own parser; the format of
both is in [duckdb-acl's Management SQL](https://hugr-lab.github.io/duckdb-acl/management-sql). In YAML `on`, `yes` and
`no` are text, as YAML 1.2 has it.

The tool refuses, before it asks a node: a file of two sets, a policy file in a set's folder that no pattern takes, a set
without files, a symbolic link.

## The commands

```sh
hugr-policy check                       # the files alone, no node
hugr-policy plan                        # what a sync would do
hugr-policy sync                        # do it; a removal needs the plan that was read:
hugr-policy sync --plan 9c435ee15b6a9da1
hugr-policy export --set sales_model    # begin a repository from what the node holds
```

| Exit code | |
| --- | --- |
| `0` | no difference, or synced |
| `2` | `plan`: there is a difference |
| `1` | refused, or an error |

- All the sets are one plan, one transaction and one policy version. `--set` takes some of them.
- A plan's id is of the files and of the policy. If either changed since, the sync is refused: plan again.
- `plan --out plan.json` keeps the plan for `sync --plan-file plan.json`.
- `--format markdown` is for a pull request's comment. `--public` leaves out what the policy holds now: somebody's change
  by hand is in no file of the repository.
- The last file of a set is removed by `--empty <set>`, never by files that are not there.
- `export` writes `.sql` files, or `--form json`. A file that is there stays unless `--force` is given.

## The node, and who signs in

`--node grpc+tls://host:port`, or the variable `HUGR_POLICY_NODE`. A person signs in through the browser. A pipeline names
one of these:

| Option | For |
| --- | --- |
| `--token-env NAME`, `--token-file FILE`, `--token-command COMMAND` | a token the CI system gives its job |
| `--workload-file FILE`, or `HUGR_POLICY_WORKLOAD_FILE` | a pod's service account token |
| `--azure APPLICATION` | a managed identity |
| `--option NAME=VALUE`, or `HUGR_POLICY_OPTIONS`, one a line | any [option of the driver](adbc.md): `acl.ca_file`, `acl.issuer` |

A token or a password is never an argument: a command line is seen by others.

## Two identities

A pull request runs what its author wrote, the pipeline's own file included. So its job signs in as one that may only
compare, and what may write is out of its reach:

```sql
ACL ADMIN CREATE ROLE policy_plan;
ACL ADMIN CREATE ROLE policy_sync;
ACL ADMIN GRANT PLAN ON POLICY SET sales_model  TO ROLE policy_plan;
ACL ADMIN GRANT PLAN ON POLICY SET sales_access TO ROLE policy_plan;
ACL ADMIN GRANT SYNC ON POLICY SET sales_model  TO ROLE policy_sync;
ACL ADMIN GRANT SYNC ON POLICY SET sales_access TO ROLE policy_sync;
ACL ADMIN GRANT SOURCE sales_pg TO ROLE policy_plan; -- the sources the tables are over
ACL ADMIN GRANT SOURCE sales_pg TO ROLE policy_sync;
```

A role with a right to a set administers, so the node gives it by a mapping of the client alone, as below, and never as
`ROLES CONSTANT`. Whoever may push a branch may run a command as the first one: it reads what the plan shows of these sets.

### Azure DevOps

[`azure-pipelines.yml`](../examples/policy/repository/azure-pipelines.yml). Two service connections with workload identity
federation, `hugr-policy-plan` and `hugr-policy-sync`, a principal each. The second one's **Approvals and checks** hold an
approval and a branch control for `refs/heads/main`; Azure keeps them outside the YAML, so a branch cannot take them away.
In Azure Repos the pull request's run is a **Build validation** of main's branch policy.

```sql
ACL ADMIN CREATE ISSUER entra URL 'https://login.microsoftonline.com/<tenant>/v2.0';
ACL ADMIN CREATE CLIENT policy ISSUER entra AUDIENCES ('<application id>') ROLES FROM ('oid');
ACL ADMIN MAP CLAIM '<object id of the first principal>'  FROM CLIENT policy TO ROLE policy_plan;
ACL ADMIN MAP CLAIM '<object id of the second principal>' FROM CLIENT policy TO ROLE policy_sync;
```

The application the tokens are for has `requestedAccessTokenVersion` 2 in its manifest, or their issuer is another one.

### Gitea

A runner takes whatever workflow of its repository names its label, and a pull request writes both. **A runner that may
sync must not serve the policy's repository.** So there are two:

| Repository | Who pushes | Its runner |
| --- | --- | --- |
| the policy's: [`repository/`](../examples/policy/repository) | the team | `hugr-policy-plan`: a pull request gets the plan as a comment |
| [`policy-deploy`](../examples/policy/policy-deploy) | administrators alone | `hugr-policy-sync`: syncs the protected branch every 15 minutes |

A sync that would remove something fails on the schedule and shows the plan. Whoever read it runs the workflow by hand with
the plan's id. In `policy-deploy` set the variable `POLICY_REPOSITORY` and the secret `POLICY_READ_TOKEN`, a token that
only reads the policy's repository. Protect its main branch, and the policy's.

Both runners are pods of [one image](../examples/policy/gitea-runner), a service account each. The node trusts the
cluster's issuer:

```sql
ACL ADMIN CREATE ISSUER cluster URL 'https://kubernetes.default.svc.cluster.local' KUBERNETES;
ACL ADMIN CREATE CLIENT policy ISSUER cluster AUDIENCES ('hugr') ROLES FROM ('sub');
ACL ADMIN MAP CLAIM 'system:serviceaccount:ci:hugr-policy-plan' FROM CLIENT policy TO ROLE policy_plan;
ACL ADMIN MAP CLAIM 'system:serviceaccount:ci:hugr-policy-sync' FROM CLIENT policy TO ROLE policy_sync;
```

### Another system

It needs two things: a token of its own for the job (GitHub's and GitLab's OIDC tokens do), and a place for the second
identity that a branch cannot reach, such as a protected environment. Map that place's own claim: for GitHub `sub` is
`repo:corp/sales-policy:environment:policy`.
