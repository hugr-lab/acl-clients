"""hugr-policy without a node (spec 020)."""
import json

import pytest

pytest.importorskip("yaml")

from hugr_acl.policy import cli, node
from hugr_acl.policy.files import Config, PolicyError, pattern, read_yaml
from hugr_acl.policy.show import Plan

CONFIG = "repository: corp/sales\nsets:\n  model: model/**\n  access: [access/**, roles/*.sql]\n"


@pytest.fixture
def repo(tmp_path):
    def write(**files):
        for name, text in {"hugr-policy.yml": CONFIG, "model/eu/orders.sql": "CREATE ROLE \"it's\";\n",
                           "access/a.json": '[{"kind": "role", "name": "b"}]', **files}.items():
            path = tmp_path / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8", newline="\n")
        return tmp_path / "hugr-policy.yml"
    return write


def entries(path, sets=()):
    config = Config.read(path)
    config.find(list(sets))
    return config.entries(list(sets))


@pytest.mark.parametrize("glob, name, met", [
    ("model/**", "model/a.sql", True), ("model/**", "model/a/b.sql", True), ("model/**", "models/a.sql", False),
    ("**/*.sql", "a.sql", True), ("**/*.sql", "a/b/c.sql", True), ("roles/*.sql", "roles/a/b.sql", False),
    ("roles/?.sql", "roles/a.sql", True), ("a.b/*", "axb/c", False), ("**", "a/b", True), ("m/**/x.sql", "m/x.sql", True)])
def test_pattern(glob, name, met):
    assert bool(pattern(glob).match(name)) is met


def test_an_sql_file_goes_whole(repo):
    sent = entries(repo())
    assert sent == [{"set": "model", "kind": "sql", "file": "model/eu/orders.sql", "sql": "CREATE ROLE \"it's\";\n"},
                    {"set": "access", "kind": "role", "name": "b"}]
    assert [entry["set"] for entry in entries(repo(), ["access"])] == ["access"]


@pytest.mark.parametrize("files, why", [
    ({"hugr-policy.yml": "sets:\n  a: model/**\n  b: '**/*.sql'\n"}, "is of 2 sets: a, b"),
    ({"roles/a.yaml": "kind: role"}, "roles/a.yaml lies among the policy's files and is of no set"),
    ({"hugr-policy.yml": "sets:\n  a: model/**\n  gone: gone/**\n"}, "gone has no files"),
    ({"hugr-policy.yml": "sets:\n  a: ../**\n"}, "is no pattern"),
    ({"hugr-policy.yml": "sets:\n  a: model/**\nnode: x\n"}, 'there is no "node"'),
    ({"hugr-policy.yml": "sets:\n  a: model/**\n  a: access/**\n"}, '"a" stands twice'),
    ({"hugr-policy.yml": ""}, 'write "sets:"'),
    ({"access/a.json": '{"kind": "role", "kind": "grant"}'}, '"kind" stands twice'),
    ({"access/a.json": '{"kind": }'}, "access/a.json:1"),
    ({"access/a.json": '["role"]'}, "an entry is an object"),
    ({"access/a.json": '{"set": "model", "kind": "role"}'}, 'says it is of "model"'),
])
def test_refused_before_a_node_is_asked(repo, files, why):
    with pytest.raises(PolicyError, match=why.replace("(", r"\(")):
        entries(repo(**files))


def test_no_link_is_followed(repo, tmp_path):
    path = repo()
    (tmp_path / "secret").write_text("the runner's")
    (tmp_path / "model/x.sql").symlink_to(tmp_path / "secret")
    with pytest.raises(PolicyError, match="model/x.sql is a symbolic link"):
        entries(path)
    (tmp_path / "model/x.sql").unlink()
    (tmp_path / "model/all").symlink_to(tmp_path)
    with pytest.raises(PolicyError, match="model/all is a symbolic link"):
        entries(path)


def test_not_utf8(repo, tmp_path):
    path = repo()
    (tmp_path / "model/x.sql").write_bytes(b"\xff\xfe")
    with pytest.raises(PolicyError, match="not UTF-8"):
        entries(path)


def test_yaml_is_12():
    read = read_yaml("kind: reference\non: {customer: id}\nname: no\nsince: 2026-01-01\noptional: true\npos: 3\n", "a.yaml")
    assert read == [{"kind": "reference", "on": {"customer": "id"}, "name": "no", "since": "2026-01-01", "optional": True,
                     "pos": 3}]
    assert read_yaml("a: 1\n---\n---\nb: 2\n", "a.yaml") == [{"a": 1}, {"b": 2}]
    with pytest.raises(PolicyError, match='a.yaml:2: "masks" stands twice'):
        read_yaml("masks: {}\nmasks: {}\n", "a.yaml")
    with pytest.raises(PolicyError, match="could not determine a constructor"):
        read_yaml("a: !!python/object/apply:os.system [id]\n", "a.yaml")
    assert read_yaml("base: &b {x: 1}\nc: {<<: *b, y: 2}\n", "a.yaml")[0]["c"] == {"x": 1, "y": 2}


def test_statement():
    sql = node.statement("SYNC", [{"set": "m", "sql": "it's \"é\""}], repository="o'r", plan="p1")
    assert sql == "SYNC POLICY SETS '[{\"set\": \"m\", \"sql\": \"it''s \\\"é\\\"\"}]' REPOSITORY 'o''r' PLAN 'p1'"
    assert node.statement("PLAN", [], empty='a"b') == 'PLAN POLICY SET "a""b" EMPTY'
    assert node.export_statement("sql", catalog="Sales") == 'EXPORT POLICY CATALOG "Sales" AS SQL'


def row(action, **said):
    return {**dict.fromkeys(("set", "kind", "catalog", "name", "role", "before", "after", "note")), "action": action, **said}


PLANNED = [row("create", set="m", kind="table", catalog="sales", name="orders", after="a"),
           row("remove", set="m", kind="grant", catalog="sales", name="x", role="r", before="by <b>hand</b> | @all"),
           row("plan", name="9c43", note="1 to create, 1 to remove")]


@pytest.fixture
def answer(monkeypatch):
    sent = []

    def answers(rows):
        monkeypatch.setattr(node, "rows", lambda uri, options, sql: sent.append((uri, options, sql)) or rows)
        return sent
    return answers


def test_plan_answers_by_its_exit_code(repo, answer, capsys, tmp_path):
    path = str(repo())
    asked = ["plan", "--config", path, "--node", "grpc://n"]
    sent = answer(PLANNED)
    assert cli.main([*asked, "--out", str(tmp_path / "plan.json")]) == cli.DIFFERS
    out = capsys.readouterr().out
    assert out.index("- remove  grant sales.x to r [m]") < out.index("+ create  table sales.orders [m]")
    assert out.rstrip().splitlines()[-1].startswith("Plan 9c43: 1 to remove, 1 to create")
    assert sent[0][2].startswith("PLAN POLICY SETS '[") and sent[0][2].endswith("REPOSITORY 'corp/sales'")
    assert cli.main(["sync", *asked[1:], "--plan-file", str(tmp_path / "plan.json")]) == cli.SAME
    assert sent[-1][2].endswith(" PLAN '9c43'")
    answer([row("unchanged")])
    assert cli.main(asked) == cli.SAME
    answer([row("refused", kind="grant", note="why")])
    assert cli.main(asked) == cli.REFUSED
    assert "why" in capsys.readouterr().out


def test_an_unchanged_plan_file_asks_no_node(repo, answer, tmp_path):
    sent = answer([row("unchanged")])
    asked = ["--config", str(repo()), "--node", "grpc://n"]
    assert cli.main(["plan", *asked, "--out", str(tmp_path / "p.json")]) == cli.SAME
    assert cli.main(["sync", *asked, "--plan-file", str(tmp_path / "p.json")]) == cli.SAME
    assert len(sent) == 1
    (tmp_path / "p.json").write_text(Plan([row("refused")]).json())
    assert cli.main(["sync", *asked, "--plan-file", str(tmp_path / "p.json")]) == cli.REFUSED


def test_markdown_shows_a_policys_text_as_text(repo, answer, capsys):
    answer(PLANNED)
    asked = ["plan", "--config", str(repo()), "--node", "grpc://n", "--format", "markdown"]
    cli.main(asked)
    shown = capsys.readouterr().out
    assert "<b>" not in shown and "@all" not in shown and "&#60;b&#62;hand" in shown
    cli.main([*asked, "--public"])
    assert "hand" not in capsys.readouterr().out


@pytest.mark.parametrize("form", ["text", "markdown", "json"])
def test_a_policys_text_is_no_command_of_a_log(repo, answer, capsys, form):
    text = "x\n##vso[task.setvariable variable=a]b\x1b[31m\n::error::c"
    answer([row("change", set="m", kind="table", name=text, before=text, note=text)])
    cli.main(["plan", "--config", str(repo()), "--node", "grpc://n", "--format", form])
    shown = capsys.readouterr().out
    assert "##vso" not in shown and "\x1b" not in shown
    assert not any(line.strip().startswith("::") for line in shown.splitlines())
    if form == "json":
        assert json.loads(shown)["lines"][0]["before"] == text


def test_nor_is_a_files_name(repo, capsys):
    assert cli.main(["check", "--config", str(repo(**{"model/##vso[a]b.md": "x"}))]) == cli.SAME
    assert "[a]b.md" in (said := capsys.readouterr().err) and "##vso" not in said


def test_a_wrong_command_line_is_no_difference(repo, capsys, monkeypatch):
    with pytest.raises(SystemExit) as stopped:
        cli.main(["plan", "--nope"])
    assert stopped.value.code == cli.REFUSED
    monkeypatch.delenv("HUGR_POLICY_NODE", raising=False)
    path = str(repo())
    assert cli.main(["plan", "--config", path]) == cli.REFUSED
    assert "name the node" in capsys.readouterr().err
    assert cli.main(["plan", "--config", path, "--node", "n", "--option", "acl.token=s3cret"]) == cli.REFUSED
    assert "s3cret" not in capsys.readouterr().err


def test_who_signs_in(repo, answer, monkeypatch, tmp_path):
    asked = ["plan", "--config", str(repo()), "--node", "grpc://n"]
    sent = answer([row("unchanged")])
    monkeypatch.setenv("CI_TOKEN", "t1\n")
    assert cli.main([*asked, "--token-env", "CI_TOKEN", "--option", "acl.issuer=corp"]) == cli.SAME
    assert sent[-1][1] == {"acl.token": "t1", "acl.issuer": "corp"}
    assert cli.main([*asked, "--token-command", "echo t2"]) == cli.SAME
    assert sent[-1][1] == {"acl.token": "t2"}
    assert cli.main([*asked, "--token-command", "false"]) == cli.REFUSED
    assert cli.main([*asked, "--token-env", "NO_SUCH"]) == cli.REFUSED
    assert cli.main([*asked, "--workload-file", "/t"]) == cli.SAME
    assert sent[-1][1]["acl.workload.token_file"] == "/t"
    monkeypatch.setenv("HUGR_POLICY_WORKLOAD_FILE", "/pod")
    monkeypatch.setenv("HUGR_POLICY_OPTIONS", "acl.ca_file=/ca.crt\nacl.issuer=corp\n")
    assert cli.main([*asked, "--option", "acl.issuer=other"]) == cli.SAME
    assert sent[-1][1]["acl.workload.token_file"] == "/pod"
    assert (sent[-1][1]["acl.ca_file"], sent[-1][1]["acl.issuer"]) == ("/ca.crt", "other")
    assert cli.main([*asked, "--token-env", "CI_TOKEN"]) == cli.SAME
    assert "acl.workload.token_file" not in sent[-1][1]


def test_export(answer, tmp_path, capsys):
    exported = [{"file": name, "kind": "table", "catalog": "s", "name": "t", "role": None, "entry": entry, "note": note}
                for name, entry, note in (("s/Orders.sql", "A;", None), ("s/orders.sql", "B;", None),
                                          ("roles/r.sql", None, "left out: it administers"))]
    sent = answer(exported)
    asked = ["export", "--node", "grpc://n", "--to", str(tmp_path / "out")]
    assert cli.main([*asked, "--set", "m"]) == cli.SAME
    assert sent[-1][2] == 'EXPORT POLICY SET "m" AS SQL'
    assert (tmp_path / "out/s/Orders.sql").read_text() == "A;\n\nB;\n"
    assert "it administers" in capsys.readouterr().err
    assert cli.main(asked) == cli.REFUSED
    assert cli.main([*asked, "--force"]) == cli.SAME
    answer([{**exported[0], "file": "../../x.sql"}])
    assert cli.main([*asked, "--force"]) == cli.REFUSED
    assert not (tmp_path.parent / "x.sql").exists()
    answer([{**exported[0], "file": "a.json", "entry": json.dumps({"kind": "role"})}])
    assert cli.main([*asked, "--form", "json"]) == cli.SAME
    assert json.loads((tmp_path / "out/a.json").read_text()) == [{"kind": "role"}]
