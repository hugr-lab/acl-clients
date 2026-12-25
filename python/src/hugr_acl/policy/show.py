"""A plan as a person or a program reads it."""
from __future__ import annotations

import json

COLUMNS = ("set", "action", "kind", "catalog", "name", "role", "before", "after", "note")
ORDER = {"refused": 0, "remove": 1, "release": 2, "change": 3, "adopt": 4, "create": 5}
SIGN = {"refused": "!", "remove": "-", "release": "~", "change": "~", "adopt": "=", "create": "+"}
END = ("plan", "synced", "unchanged")
SHOWN = 300  # lines of a Markdown table: a pull request's comment has a limit


class Plan:
    """The rows of `PLAN` or `SYNC`: a line for each thing, and the last one, which says what became of it."""

    def __init__(self, rows: list[dict]):
        self.lines = [row for row in rows if row["action"] not in END]
        end = [row for row in rows if row["action"] in END]
        self.outcome = end[-1]["action"] if end else ("refused" if self.lines else "unchanged")
        self.id = (end[-1]["name"] or "") if self.outcome == "plan" else ""  # what a sync is given
        self.version = (end[-1]["name"] or "") if self.outcome == "synced" else ""
        self.lines.sort(key=lambda row: ORDER.get(row["action"], 0))  # stable: the node's order within an action

    @property
    def refused(self) -> bool:
        return any(row["action"] == "refused" for row in self.lines)

    def public(self) -> None:
        for row in self.lines:
            row["before"] = None

    def counts(self) -> str:
        said = {}
        for row in self.lines:
            said[row["action"]] = said.get(row["action"], 0) + 1
        return ", ".join(f"{count} to {action}" if action != "refused" else f"{count} refused"
                         for action, count in said.items()) or "no difference"

    def text(self) -> str:
        out = []
        for row in self.lines:
            out.append(f"{SIGN.get(row['action'], '?')} {row['action']:8}{_what(row)}")
            out += [f"      {label}: {_line(row[label])}" for label in ("before", "after", "note") if row[label]]
        out.append(self._end())
        return "\n".join(out) + "\n"

    def markdown(self) -> str:
        out = [f"### Policy: {self.counts()}"]
        if self.lines:
            out += ["", "| | Set | What | Before | After | Note |", "| --- | --- | --- | --- | --- | --- |"]
        for row in self.lines[:SHOWN]:
            cells = (row["action"], row["set"], _what(row, with_set=False), row["before"], row["after"], row["note"])
            out.append("| " + " | ".join(_cell(cell) for cell in cells) + " |")
        if len(self.lines) > SHOWN:
            out.append(f"\n… and {len(self.lines) - SHOWN} more: the whole plan is in the job's output.")
        out += ["", self._end(), ""]
        return "\n".join(out)

    def json(self) -> str:
        said = json.dumps({"outcome": self.outcome, "plan": self.id, "version": self.version, "lines": self.lines},
                          ensure_ascii=False, indent=1)
        return said.replace("##", "#\\u0023") + "\n"  # the same text to JSON, and no command to a pipeline's log

    def _end(self) -> str:
        if self.refused:
            return "Refused: nothing would be written."
        if self.outcome == "unchanged":
            return "No difference."
        done = f"Synced, {self.version}" if self.version else f"Plan {self.id}"
        return f"{done}: {self.counts()}."


def _what(row: dict, with_set: bool = True) -> str:
    return _line(_thing(row, with_set))


def _thing(row: dict, with_set: bool) -> str:
    name = ".".join(part for part in (row["catalog"], row["name"]) if part)
    role = f" to {row['role']}" if row["role"] and name else row["role"] or ""
    return f"{row['kind'] or ''} {name}{role}".strip() + (f" [{row['set']}]" if with_set and row["set"] else "")


def _line(value: str) -> str:
    """One line of a log. Azure Pipelines runs `##vso[...]` wherever a line holds it, and a terminal its escapes: a
    policy's text is anybody's."""
    text = " ".join(str(value).split()).replace("##", "# #")
    return "".join(char if char.isprintable() else "\ufffd" for char in text)


_PLAIN = str.maketrans({char: f"&#{ord(char)};" for char in "&<>\\|`*_[]@#!~"})


def _cell(value) -> str:
    """A table's cell: a policy's text is anybody's, so nothing in it is Markdown, HTML, a link or a mention."""
    text = _line(value or "")
    return (text if len(text) <= 300 else text[:300] + "…").translate(_PLAIN).replace("://", ":&#47;/")
