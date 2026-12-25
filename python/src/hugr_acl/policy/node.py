"""The node's side: the statements sent, and the rows they answer."""
from __future__ import annotations

import json
import subprocess

from .files import PolicyError


def literal(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


def name(text: str) -> str:
    return '"' + text.replace('"', '""') + '"'


def statement(verb: str, entries: list[dict], *, empty: str = "", repository: str = "", plan: str = "") -> str:
    """PLAN or SYNC: of all the entries as one, or of the one set to be emptied."""
    if empty:
        sql = f"{verb} POLICY SET {name(empty)} EMPTY"
    else:
        sql = f"{verb} POLICY SETS {literal(json.dumps(entries, ensure_ascii=False))}"
    if repository:
        sql += f" REPOSITORY {literal(repository)}"
    if plan:
        sql += f" PLAN {literal(plan)}"
    return sql


def export_statement(form: str, *, policy_set: str = "", catalog: str = "") -> str:
    of = f" SET {name(policy_set)}" if policy_set else f" CATALOG {name(catalog)}" if catalog else ""
    return f"EXPORT POLICY{of}" + (" AS SQL" if form == "sql" else "")


def token_of(command: str) -> str:
    """What a command prints: `az account get-access-token …`. Its error stream is the job's own."""
    ran = subprocess.run(command, shell=True, stdout=subprocess.PIPE, text=True, check=False)
    if ran.returncode != 0:
        raise PolicyError(f"the token's command ended with {ran.returncode}")
    if not ran.stdout.strip():
        raise PolicyError("the token's command printed no token")
    return ran.stdout.strip()


def rows(uri: str, options: dict, sql: str) -> list[dict]:
    from .. import dbapi  # the driver is loaded where a node is asked: `check` needs none
    try:
        with dbapi.connect(uri, options=options, autocommit=True) as connection, connection.cursor() as cursor:
            cursor.execute(sql)
            columns = [column[0] for column in cursor.description]
            return [dict(zip(columns, row)) for row in cursor.fetchall()]
    except dbapi.Error as error:
        raise PolicyError(str(error)) from None
