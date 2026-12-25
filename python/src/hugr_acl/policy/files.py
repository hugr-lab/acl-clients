"""The repository's side: `hugr-policy.yml`, which files are of which set, and the entries they hold."""
from __future__ import annotations

import json
import os
import pathlib
import re
from dataclasses import dataclass, field

CONFIG = "hugr-policy.yml"
KINDS = (".sql", ".json", ".yaml", ".yml")


class PolicyError(Exception):
    """What the person or the pipeline has to put right."""


def _yaml():
    try:
        import yaml
    except ImportError:
        raise PolicyError('PyYAML is not installed: pip install "hugr-acl[policy]"') from None
    return yaml


def read_yaml(text: str, what: str) -> list:
    """The documents of a YAML text, by YAML 1.2's rules: `on`, `yes` and a date are text, and no key stands twice."""
    yaml = _yaml()

    class Loader(yaml.SafeLoader):
        pass

    def mapping(loader, node):
        loader.flatten_mapping(node)
        out = {}
        for key_node, value_node in node.value:
            key = loader.construct_object(key_node, deep=True)
            if not isinstance(key, str):
                raise PolicyError(f"{what}:{key_node.start_mark.line + 1}: the key {key!r} is no text - quote it")
            if key in out:
                raise PolicyError(f'{what}:{key_node.start_mark.line + 1}: "{key}" stands twice')
            out[key] = loader.construct_object(value_node, deep=True)
        return out

    Loader.yaml_implicit_resolvers = {
        first: [(tag, pattern) for tag, pattern in resolvers
                if tag not in ("tag:yaml.org,2002:bool", "tag:yaml.org,2002:timestamp")]
        for first, resolvers in yaml.SafeLoader.yaml_implicit_resolvers.items()}
    Loader.add_implicit_resolver("tag:yaml.org,2002:bool", re.compile(r"^(?:true|True|TRUE|false|False|FALSE)$"),
                                 list("tTfF"))
    Loader.add_constructor("tag:yaml.org,2002:map", mapping)
    try:
        return [document for document in yaml.load_all(text, Loader) if document is not None]
    except yaml.YAMLError as error:
        raise PolicyError(f"{what}: {error}") from None


def read_json(text: str, what: str):
    def pairs(items):
        out = {}
        for key, value in items:
            if key in out:
                raise PolicyError(f'{what}: "{key}" stands twice')
            out[key] = value
        return out
    try:
        return json.loads(text, object_pairs_hook=pairs)
    except json.JSONDecodeError as error:
        raise PolicyError(f"{what}:{error.lineno}: {error.msg}") from None


def pattern(glob: str) -> re.Pattern:
    """`*` and `?` within a name, `**` for any depth."""
    out = ""
    for part in re.split(r"(\*\*/|/\*\*$|^\*\*$|\*|\?)", glob):
        out += {"**/": "(?:.*/)?", "/**": "/.*", "**": ".*", "*": "[^/]*", "?": "[^/]"}.get(part) or re.escape(part)
    return re.compile(out + r"\Z", re.DOTALL)


def directory(glob: str) -> str:
    """A pattern up to its first wildcard: where its files lie. '' - the root."""
    plain = re.split(r"[*?]", glob, maxsplit=1)[0]
    return plain.rpartition("/")[0]


@dataclass
class Config:
    root: pathlib.Path
    sets: dict[str, list[str]]
    repository: str = ""
    files: dict[str, list[str]] = field(default_factory=dict)  # set -> its files, relative and sorted

    @classmethod
    def read(cls, path: pathlib.Path) -> Config:
        if not path.is_file():
            raise PolicyError(f"there is no {path}: it says which files are of which policy set")
        documents = read_yaml(_text(path, path.name), path.name)
        said = documents[0] if len(documents) == 1 else None
        if not isinstance(said, dict) or not isinstance(said.get("sets"), dict) or not said["sets"]:
            raise PolicyError(f'{path.name}: write "sets:" with a line "<set>: <pattern>" for each')
        for key in said:
            if key not in ("sets", "repository"):
                raise PolicyError(f'{path.name}: there is no "{key}" - sets, repository')
        repository = said.get("repository") or ""
        if not isinstance(repository, str):
            raise PolicyError(f"{path.name}: the repository's name is a text")
        sets = {}
        for name, globs in said["sets"].items():
            globs = globs if isinstance(globs, list) else [globs]
            for glob in globs:
                if not isinstance(glob, str) or not glob or glob.startswith("/") or ".." in glob.split("/"):
                    raise PolicyError(f"{path.name}: {name}: {glob!r} is no pattern of files beside {path.name}")
            if not globs:
                raise PolicyError(f"{path.name}: {name} has no pattern")
            sets[name] = [glob.removeprefix("./") for glob in globs]
        return cls(path.parent.resolve(), sets, repository)

    def find(self, wanted: list[str], own: str = CONFIG) -> list[str]:
        """Give each set its files and answer what a pattern met that is no policy file. All sets are looked at,
        whichever are wanted: a file of two sets is wrong for both."""
        for name in wanted:
            if name not in self.sets:
                raise PolicyError(f'there is no set "{name}" in {own}: {", ".join(self.sets)}')
        patterns = {name: [pattern(glob) for glob in globs] for name, globs in self.sets.items()}
        places = {directory(glob) for globs in self.sets.values() for glob in globs}
        self.files = {name: [] for name in self.sets}
        others, wrong = [], []
        for relative in self._walk():
            if relative == own:
                continue
            of = [name for name, any_of in patterns.items() if any(one.match(relative) for one in any_of)]
            policy = relative.lower().endswith(KINDS)
            if of and (self.root / relative).is_symlink():
                wrong.append(f"{relative} is a symbolic link: only files of the repository are read")
            elif len(of) > 1:
                wrong.append(f"{relative} is of {len(of)} sets: {', '.join(of)}")
            elif of and policy:
                self.files[of[0]].append(relative)
            elif of:
                others.append(relative)
            elif policy and any(place and relative.startswith(place + "/") for place in places):
                wrong.append(f"{relative} lies among the policy's files and is of no set")
        wrong += [f"{name} has no files: a set is emptied by --empty {name}, never by files that are not there"
                  for name in wanted or self.sets if not self.files[name]]
        if wrong:
            raise PolicyError("\n".join(wrong))
        return others

    def _walk(self):
        found = []
        for where, directories, names in os.walk(self.root):
            here = pathlib.Path(where)
            # a link to a directory is met as a name of its own, never entered
            links = [name for name in directories if (here / name).is_symlink()]
            directories[:] = [name for name in directories if name not in links and name != ".git"]
            found += [(here / name).relative_to(self.root).as_posix() for name in names + links]
        return sorted(found)

    def entries(self, wanted: list[str]) -> list[dict]:
        out = []
        for name in wanted or self.sets:
            for relative in self.files[name]:
                text = _text(self.root / relative, relative)
                if relative.lower().endswith(".sql"):
                    out.append({"set": name, "kind": "sql", "file": relative, "sql": text})
                    continue
                read = read_json(text, relative) if relative.lower().endswith(".json") else read_yaml(text, relative)
                for entry in _flat(read):
                    if not isinstance(entry, dict):
                        raise PolicyError(f"{relative}: an entry is an object with a kind, not {entry!r}")
                    if entry.get("set", name) != name:
                        raise PolicyError(f'{relative}: the entry says it is of "{entry["set"]}", and the file is of '
                                          f'"{name}"')
                    out.append({"set": name, **entry})
        return out


def _flat(value):
    if isinstance(value, list):
        for item in value:
            yield from _flat(item)
    else:
        yield value


def _text(path: pathlib.Path, what: str) -> str:
    try:
        return path.read_bytes().decode("utf-8-sig")
    except UnicodeDecodeError:
        raise PolicyError(f"{what} is not UTF-8") from None
