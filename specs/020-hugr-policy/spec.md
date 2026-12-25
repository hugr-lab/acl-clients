# Spec 020: `hugr-policy` - a node's policy kept in files

- **Status**: implemented
- **Date**: 2026-12-25
- **Author**: Claude, on the owner's decisions of 2026-12-24 / 25 (one tool, no CI system's own; Azure DevOps and Gitea
  are built for and tested; optional everywhere; a repository of policy is usually a private one)
- **Builds on**: duckdb-acl spec 239 (policy sets: `PLAN`, `SYNC`, `EXPORT POLICY`), our specs 018 and 019 (the package
  `hugr-acl`, its sign-in)

## Problem

A node plans and syncs a policy set from entries it is sent. Somebody has to read the repository, say which file is of
which set, sign in, send it all, show the plan where a person reads it, and carry its id to the sync. Without a tool every
team writes that script, and each forgets something: a folder that did not check out, a plan nobody saw.

## Design

A command of the Python package: `pip install "hugr-acl[policy]"` (the extra is PyYAML), or `python -m hugr_acl.policy`.

```
hugr-policy check                                  the files alone: no node
hugr-policy plan   [--set S]... [--format text|markdown|json] [--out FILE] [--public]
hugr-policy sync   [--set S]... [--plan ID | --plan-file FILE]
hugr-policy export [--set S | --catalog C] [--form sql|json] [--to DIRECTORY] [--force]
```

### `hugr-policy.yml`

```yaml
repository: corp/sales-policy     # optional: kept with the set, so that another repository cannot sync it by mistake
sets:
  sales_model:  model/**
  sales_access: [access/**, roles/*.sql]
```

- A pattern is relative to the file: `*` and `?` inside a name, `**` for any depth.
- Policy files are `.sql`, `.json`, `.yaml`, `.yml`. Anything else a pattern meets (a README) is not one.
- **Refused before any node is asked**: a file of two sets; a policy file that lies in a set's directory and no pattern
  takes; a set without files; a symbolic link (it could bring a file of the runner into a plan); a file that is not
  UTF-8. A set's directory is its pattern up to the first wildcard.
- The file names no node, no user and no right. The node decides what a set may hold and who syncs it.

### What is sent

- One statement, `PLAN POLICY SETS '<json>'` or `SYNC POLICY SETS '<json>' … PLAN '<id>'`: all the sets of the file, one
  plan, one version. `--set` takes some of them.
- **An SQL file goes whole**, as `{"set", "kind": "sql", "file", "sql"}`. The node reads it with duckdb's own parser. The
  tool never splits it or looks into it.
- A JSON or YAML file is an entry or a list of them; the tool adds `set`. A key written twice is refused in both. YAML is
  read by YAML 1.2's rules: `on`, `off`, `yes` and `no` are text and a date is text, or the entry of a reference (`on:`)
  would be read as a boolean.
- **A set is emptied** by `--empty S` alone, never by files that are not there.

### Signing in

`--node` (`HUGR_POLICY_NODE`) is the address. Who signs in, one of:

| Option | For |
| --- | --- |
| `--token-env NAME`, `--token-file FILE`, `--token-command CMD` | a token the CI system gives its job |
| `--workload-file FILE` | a pod's service account token, read again when it is renewed |
| `--azure APP [--azure-client-id ID]` | a managed identity |
| nothing | a person: the browser or a device code |
| `--option NAME=VALUE` | any option of the ADBC driver (`docs/adbc.md`) |

A token is never an argument: those are seen in the process list and in a CI log.

### What it answers

- `0` no difference, or synced; `2` a difference (`plan` alone); `1` a refusal or an error, a wrong command line
  included.
- `text` for a terminal, `markdown` for a pull request, `json` for a program and for `--plan-file`. Removals come first.
- `--public` leaves out what the policy holds now (`before`): it may be a change made by hand that is in no file of the
  repository.
- `sync` prints the plan it wrote. A sync that removes needs the plan's id, and the node refuses an id that is not
  today's. The tool never plans and syncs by itself in one go: nobody would have read it.

### Export

`hugr-policy export` writes `EXPORT POLICY`'s entries into the current directory, or `--to`. A file that is
there is not overwritten without `--force`, and no name leaves the directory. Names that differ only by case share a
file. What a file cannot say is listed with its reason.

### CI

`examples/policy/` holds a small repository and, beside it, what each CI system needs. The page `docs/policy.md` says how
each signs in without a secret. **What may sync must be out of a pull request's reach**, and a pull request edits the
pipeline's own file:

- **Azure DevOps**: two service connections (workload identity federation), one principal with `PLAN` and one with
  `SYNC`. The second carries an approval and a branch check, which Azure keeps outside the YAML. The merge plans, a person
  approves the plan, `sync --plan-file` writes it.
- **Gitea** has no protected environments, and a runner is picked by `runs-on` alone, which the pull request writes: any
  branch reaches every runner of its repository. So the policy's repository has a runner with `PLAN`, and the one with
  `SYNC` serves another repository, `policy-deploy`, which administrators alone push to. It syncs the protected branch on a
  schedule; a removal waits for a person, who runs it by hand with the plan's id.

A runner's sign-in is its own to know: `HUGR_POLICY_NODE`, `HUGR_POLICY_WORKLOAD_FILE` and `HUGR_POLICY_OPTIONS` are its
environment, and the workflow names none of them.

## Enforcement & security

- The node decides; the tool gives nothing. A token stays in memory and is in no message.
- A pull request's files are hostile text to the runner: read, never run. YAML by the safe loader, no links followed.
- The identity of a pull request's job holds `PLAN` alone. Whoever may push a branch there may run a command as it.
- What is printed starts no command of a CI system's log (`##vso[…]`, `::…`) and no escape of a terminal, whatever a
  policy's text holds.

## Tests

- Unit: patterns, each refusal, YAML 1.2, the statement sent, quoting, exit codes, Markdown escaping, `--public`, an
  export that would leave its directory.
- `dev/policy-e2e.sh` on a real node: check, plan (2), sync, plan (0), a change by hand, a removal without the id and with
  it, a stale id, a role with `PLAN` alone, export into an empty directory that plans as no difference.
- `dev/policy-gitea-e2e.sh`: the Gitea example as it stands on a Gitea with its two runners - a pull request's comment, the
  sync of the branch, a removal that waits for its id, a refusal. Its runners sign in as native users; the pod's token is
  duckdb-acl spec 225's to test.
- The Azure DevOps example, run by hand on 2026-12-25 in an organisation, with an agent of its own: Entra tokens without a secret, a
  pull request's plan, a branch that asks for the connection that writes (refused by the branch control), the merge's
  approval and sync.

## Alternatives

- **A command of the CLI of duckdb or of the node**: a runner would carry a database to send text.
- **A plugin per CI system**: more code to keep than the few lines around one command.
- **SQL split by the tool**: a second parser of duckdb's language, wrong the day the grammar moves.
