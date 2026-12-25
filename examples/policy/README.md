# A policy kept in files

- [`repository/`](repository) - a policy's repository: `hugr-policy.yml`, the files, and the pipelines of Azure DevOps
  (`azure-pipelines.yml`) and Gitea (`.gitea/workflows/plan.yml`)
- [`policy-deploy/`](policy-deploy) - Gitea only: the repository that syncs, which administrators alone push to
- [`gitea-runner/`](gitea-runner) - Gitea only: the runner's image and its pod

What to set up on the node and why there are two identities: [docs/policy.md](../../docs/policy.md).
