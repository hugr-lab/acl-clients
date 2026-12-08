# Contributing to acl-clients

Thank you for helping with acl-clients. Bug reports, questions and pull requests are welcome.

## Before you start

- **Open an issue first** for anything larger than a small fix - a feature, a change in behaviour, a new flow or
  example - so we agree on the approach before you write the code. A small fix (a typo, a clear bug with its test)
  can go straight to a pull request.
- A feature is described in a short spec under `specs/` (`specs/NNN-slug/spec.md`, like the ones there), updated
  with the code.
- Every change lands with tests: unit tests against the fake IdP, and an e2e case for a flow that talks to a real
  node. The builds run in Docker; [CLAUDE.md](CLAUDE.md) has the commands and the style.

## Developer Certificate of Origin

acl-clients is licensed under the MIT License ([LICENSE](LICENSE)), and contributions come in under the same
licence. We ask for no contributor licence agreement; instead each commit is signed off: a `Signed-off-by:` line in
a commit's message certifies the [Developer Certificate of Origin 1.1](DCO) for that commit - in short, that you
wrote the change or otherwise have the right to submit it under the project's open source licence, and that the
record of it is public. This summary is not the certificate: read the [DCO](DCO), it is short.

Sign off each commit with `-s`; git adds the line from your `user.name` and `user.email`:

```sh
git commit -s -m "Fix the thing"
# the message ends with:
# Signed-off-by: Jane Doe <jane@example.com>
```

Forgot it? Sign off what you have and push again:

```sh
git commit --amend -s --no-edit       # the last commit
git rebase --signoff HEAD~3           # the last three commits (the check's message names the exact base)
git push --force-with-lease
```

A check on every pull request (`.github/workflows/dco.yml`) names each commit without a sign-off. Pull requests by
the maintainer and by bots are not checked.
