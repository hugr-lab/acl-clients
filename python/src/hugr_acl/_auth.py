"""Who a pool signs in as, named by where each credential is read - never by its value."""
from __future__ import annotations

from dataclasses import dataclass, field


@dataclass(frozen=True)
class Credential:
    """Where a secret or a workload's token is read, again at each sign-in."""
    kind: str  # file, env, gcp, azure, aws
    where: str
    identity: str = ""


def token_file(path) -> Credential:
    """A workload's token in a file: a Kubernetes projected token, a SPIFFE JWT-SVID, one Vault renders."""
    return Credential("file", str(path))


def secret_file(path) -> Credential:
    """A client secret or a password in a file."""
    return Credential("file", str(path))


def secret_env(name: str) -> Credential:
    """A secret in an environment variable - for a developer's machine."""
    return Credential("env", name)


def gcp(audience: str) -> Credential:
    """The Google service account's identity token for an audience."""
    return Credential("gcp", audience)


def azure(resource: str, client_id: str = "") -> Credential:
    """The managed identity's Entra token for an application; `client_id` picks a user-assigned identity."""
    return Credential("azure", resource, client_id)


def aws(audience: str) -> Credential:
    """The AWS role's web identity token for an audience."""
    return Credential("aws", audience)


@dataclass(frozen=True)
class Assertion:
    source: Credential


def assertion(source: Credential) -> Assertion:
    """An identity provider's client that proves itself by a workload's token: it has no secret."""
    return Assertion(source)


@dataclass(frozen=True)
class Principal:
    """Who a pool is: `workload`, `client_credentials` or `native_user`."""
    options: dict = field(repr=False)


def _workload(source: Credential) -> dict:
    if source.kind == "env":
        raise ValueError("a workload's token is read from a file or a cloud, not from an environment variable")
    options = {"acl.workload.source": source.kind}
    options["acl.workload.token_file" if source.kind == "file" else "acl.workload.audience"] = source.where
    if source.identity:
        options["acl.workload.identity"] = source.identity
    return options


def _secret(prefix: str, source: Credential) -> dict:
    if source.kind not in ("file", "env"):
        raise ValueError(f"a secret is read from a file or an environment variable, not from {source.kind}: "
                         "assertion(...) proves a client by a workload's token")
    return {f"{prefix}secret_{source.kind}": source.where}


def workload(token: Credential) -> Principal:
    """The workload's own token, used directly: the node trusts its issuer."""
    return Principal({"acl.flow": "workload", "acl.workload.use": "bearer", **_workload(token)})


def client_credentials(client_id: str, auth: Credential | Assertion) -> Principal:
    """A service account of the identity provider, proven by a secret or by `assertion(...)`."""
    if isinstance(auth, Assertion):
        return Principal({"acl.flow": "workload", "acl.workload.use": "assertion", "acl.client": client_id,
                          **_workload(auth.source)})
    return Principal({"acl.flow": "client_credentials", "acl.client": client_id, **_secret("acl.", auth)})


def native_user(name: str, password: Credential) -> Principal:
    """A user of the node's own."""
    return Principal({"acl.flow": "password", "acl.account": "native", "username": name, **_secret("acl.", password)})


@dataclass(frozen=True)
class Exchange:
    options: dict = field(repr=False)


def exchange(audience: str, *, scope: str = "", client_id: str = "", auth: Credential | Assertion | None = None,
             subject_token_type: str = "", params: dict | None = None) -> Exchange:
    """Exchange each user's token at the identity provider for the user's token for the platform (RFC 8693). Without
    `auth` the pool's own `client_credentials` makes the exchange. What it exchanged is kept in memory only."""
    options = {"acl.exchange.audience": audience, "acl.exchange.scope": scope, "acl.exchange.client": client_id,
               "acl.exchange.subject_token_type": subject_token_type}
    if isinstance(auth, Assertion):
        if auth.source.kind != "file":
            raise ValueError("an exchange's assertion is read from a file")
        options["acl.exchange.token_file"] = auth.source.where
    elif auth is not None:
        options.update(_secret("acl.exchange.", auth))
    options.update({f"acl.exchange.param.{k}": v for k, v in (params or {}).items()})
    return Exchange({k: v for k, v in options.items() if v})
