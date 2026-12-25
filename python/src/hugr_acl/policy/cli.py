"""The command line of `hugr-policy`."""
from __future__ import annotations

import argparse
import json
import os
import pathlib
import sys

from . import node
from .files import CONFIG, Config, PolicyError
from .show import Plan, _line as line

SAME, REFUSED, DIFFERS = 0, 1, 2


class Parser(argparse.ArgumentParser):
    def error(self, message):  # argparse's own answer, 2, is a difference here
        self.print_usage(sys.stderr)
        self.exit(REFUSED, f"{self.prog}: {message}\n")


def _parser() -> Parser:
    parser = Parser(prog="hugr-policy", description="A node's policy kept in files: hugr-policy.yml says which files "
                                                    "are of which policy set.")
    commands = parser.add_subparsers(dest="command", required=True)
    files = Parser(add_help=False)
    files.add_argument("--config", default=CONFIG, type=pathlib.Path, help=f"default: {CONFIG}")
    sets = Parser(add_help=False)
    sets.add_argument("--set", action="append", default=[], dest="sets", help="these sets alone; may be repeated")
    asked = Parser(add_help=False)
    asked.add_argument("--empty", metavar="SET", default="", help="the set has no files any more: remove what it wrote")
    door = Parser(add_help=False)
    signs = door.add_argument_group("the node, and who signs in - without any of these a person does")
    signs.add_argument("--node", default=os.environ.get("HUGR_POLICY_NODE", ""),
                       help="grpc+tls://host:port, or HUGR_POLICY_NODE")
    who = signs.add_mutually_exclusive_group()
    who.add_argument("--token-env", metavar="NAME", help="a token in an environment variable")
    who.add_argument("--token-file", metavar="FILE", help="a token in a file")
    who.add_argument("--token-command", metavar="COMMAND", help="a command that prints a token")
    who.add_argument("--workload-file", metavar="FILE",
                     help="a pod's service account token, or HUGR_POLICY_WORKLOAD_FILE")
    who.add_argument("--azure", metavar="APPLICATION", help="a managed identity's token for this application")
    signs.add_argument("--azure-client-id", metavar="ID", default="", help="the user-assigned identity")
    signs.add_argument("--option", action="append", default=[], metavar="NAME=VALUE",
                       help="an option of the ADBC driver; HUGR_POLICY_OPTIONS holds one a line")
    shown = Parser(add_help=False)
    shown.add_argument("--format", choices=("text", "markdown", "json"), default="text")
    shown.add_argument("--out", type=pathlib.Path, help="write the JSON form to this file as well")
    shown.add_argument("--public", action="store_true",
                       help="leave out what the policy holds now: a change by hand is in no file of the repository")

    commands.add_parser("check", parents=[files, sets], help="read the files alone")
    commands.add_parser("plan", parents=[files, sets, asked, door, shown],
                        help="what a sync would do: 0 - nothing, 2 - something, 1 - it is refused")
    sync = commands.add_parser("sync", parents=[files, sets, asked, door, shown], help="write the difference")
    approved = sync.add_mutually_exclusive_group()
    approved.add_argument("--plan", default="", metavar="ID", help="the plan that was read; needed when it removes")
    approved.add_argument("--plan-file", type=pathlib.Path, metavar="FILE", help="... as plan --out wrote it")
    export = commands.add_parser("export", parents=[door], help="write the node's policy as files")
    export.add_argument("--to", type=pathlib.Path, default=pathlib.Path("."), metavar="DIRECTORY")
    what = export.add_mutually_exclusive_group()
    what.add_argument("--set", default="", dest="policy_set")
    what.add_argument("--catalog", default="")
    export.add_argument("--form", choices=("sql", "json"), default="sql")
    export.add_argument("--force", action="store_true", help="overwrite the files that are there")
    return parser


def _options(arguments) -> dict:
    options = {}
    named = os.environ.get("HUGR_POLICY_OPTIONS", "").splitlines() + arguments.option
    said = arguments.token_env or arguments.token_file or arguments.token_command or arguments.azure
    workload_file = arguments.workload_file or ("" if said else os.environ.get("HUGR_POLICY_WORKLOAD_FILE", ""))
    if arguments.token_env:
        token = os.environ.get(arguments.token_env, "").strip()
        if not token:
            raise PolicyError(f"the variable {arguments.token_env} holds no token")
        options["acl.token"] = token
    elif arguments.token_file:
        token = pathlib.Path(arguments.token_file).read_text(encoding="utf-8").strip()
        if not token:
            raise PolicyError(f"{arguments.token_file} holds no token")
        options["acl.token"] = token
    elif arguments.token_command:
        options["acl.token"] = node.token_of(arguments.token_command)
    elif workload_file or arguments.azure:
        from .._auth import azure, token_file, workload
        source = token_file(workload_file) if workload_file else azure(arguments.azure, arguments.azure_client_id)
        options.update(workload(source).options)
    for option in filter(None, map(str.strip, named)):
        key, equals, value = option.partition("=")
        if not equals:
            raise PolicyError("write --option <name>=<value>")
        if key == "acl.token" or key == "password":
            raise PolicyError(f"{key} is a secret, and a command line is seen by others: name where it is read "
                              "(--token-env, --token-file, --token-command, acl.secret_file)")
        options[key] = value
    return options


def _node(arguments) -> str:
    if not arguments.node:
        raise PolicyError("name the node: --node grpc+tls://host:port, or HUGR_POLICY_NODE")
    return arguments.node


def _read(arguments) -> tuple[Config, list[dict]]:
    config = Config.read(arguments.config)
    if getattr(arguments, "empty", ""):
        if arguments.sets:
            raise PolicyError("--empty is of one set, by itself")
        return config, []
    others = config.find(arguments.sets, arguments.config.name)
    if others:
        print(line(f"not policy files, left out: {', '.join(others)}"), file=sys.stderr)
    return config, config.entries(arguments.sets)


def _check(arguments) -> int:
    config, entries = _read(arguments)
    for name in arguments.sets or config.sets:
        print(f"{name}: {len(config.files[name])} files, {sum(entry['set'] == name for entry in entries)} entries")
    return SAME


def _plan(arguments) -> int:
    config, entries = _read(arguments)
    approved = getattr(arguments, "plan", "")
    if getattr(arguments, "plan_file", None):
        read = json.loads(arguments.plan_file.read_text(encoding="utf-8"))
        if read.get("outcome") == "unchanged":
            print("The plan holds no difference: nothing to sync.")
            return SAME
        approved = read.get("plan") or ""
        if not approved:
            raise PolicyError(f"{arguments.plan_file} holds no plan that may be synced")
    sql = node.statement(arguments.command.upper(), entries, empty=arguments.empty, repository=config.repository,
                         plan=approved)
    answered = node.rows(_node(arguments), _options(arguments), sql)
    plan = Plan([{**({"set": arguments.empty} if arguments.empty else {}), **row} for row in answered])
    if arguments.public:
        plan.public()
    if arguments.out:
        arguments.out.write_text(plan.json(), encoding="utf-8")
    sys.stdout.write({"text": plan.text, "markdown": plan.markdown, "json": plan.json}[arguments.format]())
    if plan.refused:
        return REFUSED
    return DIFFERS if arguments.command == "plan" and plan.outcome != "unchanged" else SAME


def _export(arguments) -> int:
    answered = node.rows(_node(arguments), _options(arguments),
                         node.export_statement(arguments.form, policy_set=arguments.policy_set,
                                               catalog=arguments.catalog))
    root = arguments.to.resolve()
    files: dict[str, tuple[pathlib.Path, list[str]]] = {}  # by the name as a file system that folds case holds it
    left_out = []
    for row in answered:
        if not row["entry"]:
            name = ".".join(part for part in (row["catalog"], row["name"]) if part)
            left_out.append(f"{row['kind']} {name}: {row['note']}")
            continue
        path = (root / row["file"]).resolve()
        if root not in path.parents:
            raise PolicyError(f"the node names a file outside {root}: {row['file']}")
        files.setdefault(str(path).casefold(), (path, []))[1].append(row["entry"])
    there = [str(path.relative_to(root)) for path, _ in files.values() if path.exists()]
    if there and not arguments.force:
        raise PolicyError(f"{len(there)} files are there already, {there[0]} for one: --force overwrites them")
    for path, entries in files.values():
        path.parent.mkdir(parents=True, exist_ok=True)
        text = "\n\n".join(entries) if arguments.form == "sql" else "[\n" + ",\n".join(entries) + "\n]"
        path.write_text(text + "\n", encoding="utf-8", newline="\n")
    print(f"{len(files)} files written to {root}")
    for one in left_out:
        print(line(f"not in the files: {one}"), file=sys.stderr)
    return SAME


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):  # a console that has no letter for a policy's text shows its code
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="backslashreplace")
    arguments = _parser().parse_args(argv)
    try:
        return {"check": _check, "plan": _plan, "sync": _plan, "export": _export}[arguments.command](arguments)
    except (PolicyError, OSError, ValueError) as error:
        print("hugr-policy: " + "\n".join(map(line, str(error).splitlines())), file=sys.stderr)
        return REFUSED
