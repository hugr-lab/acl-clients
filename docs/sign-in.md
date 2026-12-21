# Signing in

Every client signs in by the same rules. It asks the node which identity providers it trusts, signs in, keeps the token
in memory and renews it ahead of its end. The node verifies the token and decides every right.

## A person

| Way | What happens |
| --- | --- |
| browser | the identity provider's login page opens; the default where a browser can be opened |
| device code | a code to enter at the provider's page on any device; the default where no browser can be opened |
| user name and password | sent to the node over TLS: a user of the node's own, or an account the node signs in at the provider |
| token | one you have; it is used as it is and never renewed |

## The identity provider

With one identity provider at the node, a client finds it by itself. With several, name one: by the node's name for it
or by its URL. The ADBC driver and the pools refuse to guess and list what the node offers; the JDBC driver takes the
first one that offers a client for the flow.

| Client | Setting |
| --- | --- |
| JDBC, DBeaver | `issuer`, `client` |
| ADBC, Python's `dbapi` | `acl.issuer`, `acl.client` (`issuer=`, `client=`) |
| the pools | `Issuer` (Go), `issuer=` (Python), `.issuer(...)` (Java) |

## A service

A service signs in as itself in one of three ways. The first needs no secret at all; prefer it wherever the service
runs in a cloud or in Kubernetes.

1. **The workload's identity.** The platform the service runs on gives it a short-lived token, and the node trusts that
   token's issuer. Nothing is stored and nothing is rotated by hand.
2. **A service account of the identity provider**, proven by the workload's token (a client assertion: still no secret)
   or by a client secret.
3. **A user of the node's own**, with a password.

Where a workload's token comes from:

| Source | Go | Python | Java | ADBC option `acl.workload.source` |
| --- | --- | --- | --- | --- |
| a file: a Kubernetes projected token, a SPIFFE JWT-SVID, one Vault renders | `TokenFile(path)` | `token_file(path)` | `Credential.file(path)` | `file`, with `acl.workload.token_file` |
| Google Cloud | `GCP(audience)` | `gcp(audience)` | `Credential.gcp(audience)` | `gcp`, with `acl.workload.audience` |
| Azure managed identity | `Azure(resource, clientID)` | `azure(resource, client_id)` | `Credential.azure(resource, clientId)` | `azure`, with `acl.workload.audience` |
| AWS | `aclaws.WebIdentity(audience)` | `aws(audience)` | `Credential.from(...)` over the AWS SDK | `aws`, with `acl.workload.audience` |

## Credentials are sources

A secret is named by **where it is read**, never by its value: a file, or an environment variable on a developer's
machine. It is read again at each sign-in, so whatever rotates it - the kubelet, Vault or OpenBao, the cloud - needs no
restart of the service, and no manifest or profile holds it. The exceptions are a password a person types and a token a
person already has.

## Tokens

- They stay in memory. Only the JDBC driver can keep them in a file, and only when told to (`tokenCache=file`).
- No token, password or secret appears in an error, in a log line or in what an option answers.
- An open session keeps working when a token ends. A sign-in that cannot be renewed silently fails the next call with
  "sign in again"; a client never opens a browser in the middle of a session.
