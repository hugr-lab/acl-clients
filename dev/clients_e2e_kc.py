"""The identity providers of dev/clients-e2e.sh, on its own Keycloak: the realm `e2e` is the platform's (users, the
service's clients), the realm `cluster` stands for a Kubernetes cluster's issuer - its client `workload` is a pod.

    KC=http://localhost:18071 KC_ADMIN_PASSWORD=... python3 clients_e2e_kc.py <out directory>

Writes the clients' secrets into <out directory> (0600) and prints nothing of them."""
import json, os, sys, time, urllib.error, urllib.parse, urllib.request

KC, OUT = os.environ["KC"], sys.argv[1]
PLATFORM, CLUSTER = f"{KC}/realms/e2e", f"{KC}/realms/cluster"
bearer = None


def call(method, path, body=None, form=None):
    data = urllib.parse.urlencode(form).encode() if form else json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(KC + path, data=data, method=method)
    request.add_header("Content-Type", "application/x-www-form-urlencoded" if form else "application/json")
    if bearer:
        request.add_header("Authorization", "Bearer " + bearer)
    with urllib.request.urlopen(request, timeout=20) as answer:
        text = answer.read()
        return json.loads(text) if text else None


for _ in range(90):
    try:
        bearer = call("POST", "/realms/master/protocol/openid-connect/token", form={
            "grant_type": "password", "client_id": "admin-cli", "username": "admin",
            "password": os.environ["KC_ADMIN_PASSWORD"]})["access_token"]
        break
    except (urllib.error.URLError, ConnectionError, TimeoutError):
        time.sleep(1)
else:
    sys.exit("Keycloak did not answer")


def audience(*values):
    return [{"name": f"aud-{i}", "protocol": "openid-connect", "protocolMapper": "oidc-audience-mapper",
             "config": {"included.custom.audience": v, "access.token.claim": "true"}} for i, v in enumerate(values)]


TENANT = [{"name": "tenant", "protocol": "openid-connect", "protocolMapper": "oidc-usermodel-attribute-mapper",
           "config": {"user.attribute": "tenant", "claim.name": "tenant", "jsonType.label": "String",
                      "access.token.claim": "true"}}]


def client(realm, client_id, **fields):
    call("POST", f"/admin/realms/{realm}/clients", {"clientId": client_id, "standardFlowEnabled": False, **fields})
    return call("GET", f"/admin/realms/{realm}/clients?clientId={client_id}")[0]["id"]


def secret(realm, client_id, uuid):
    path = os.path.join(OUT, f"{client_id}.secret")
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        f.write(call("GET", f"/admin/realms/{realm}/clients/{uuid}/client-secret")["value"])


def account(realm, uuid):
    return call("GET", f"/admin/realms/{realm}/clients/{uuid}/service-account-user")["id"]


def give(user, role):
    call("POST", f"/admin/realms/e2e/users/{user}/role-mappings/realm",
         [call("GET", f"/admin/realms/e2e/roles/{role}")])


for realm, life in (("e2e", 300), ("cluster", 600)):
    call("POST", "/admin/realms", {"realm": realm, "enabled": True, "sslRequired": "none", "accessTokenLifespan": life})
# a pod projects one token per audience: here a scope asks for each (an assertion of two audiences is refused)
for scope, value in (("for-node", "hugr"), ("for-idp", PLATFORM)):
    call("POST", "/admin/realms/cluster/client-scopes",
         {"name": scope, "protocol": "openid-connect", "protocolMappers": audience(value)})
workload = client("cluster", "workload", publicClient=False, serviceAccountsEnabled=True, fullScopeAllowed=False,
                  defaultClientScopes=["basic"], optionalClientScopes=["for-node", "for-idp"])
secret("cluster", "workload", workload)
subject = account("cluster", workload)
with open(os.path.join(OUT, "workload.sub"), "w") as f:
    f.write(subject)

profile = call("GET", "/admin/realms/e2e/users/profile")
profile["unmanagedAttributePolicy"] = "ENABLED"
call("PUT", "/admin/realms/e2e/users/profile", profile)
for role in ("analyst", "outsider", "pool"):
    call("POST", "/admin/realms/e2e/roles", {"name": role})
for name, tenant, role in (("ann", "acme", "analyst"), ("bob", "globex", "analyst"), ("eve", "acme", "outsider")):
    call("POST", "/admin/realms/e2e/users", {
        "username": name, "enabled": True, "emailVerified": True, "email": f"{name}@e2e.local", "firstName": name,
        "lastName": "user", "requiredActions": [], "attributes": {"tenant": [tenant]},
        "credentials": [{"type": "password", "value": f"{name}-pass", "temporary": False}]})
    give(call("GET", f"/admin/realms/e2e/users?username={name}&exact=true")[0]["id"], role)
client("e2e", "hugr", publicClient=False)
client("e2e", "desktop", publicClient=True, directAccessGrantsEnabled=True, protocolMappers=TENANT + audience("hugr"),
       attributes={"oauth2.device.authorization.grant.enabled": "true"})
# the service's own front: its users' tokens are for it (and the client that exchanges them), not for the platform
client("e2e", "mcp-front", publicClient=True, directAccessGrantsEnabled=True,
       protocolMappers=audience("mcp", "pool", "pool-federated"))
exchange = {"standard.token.exchange.enabled": "true"}
pool = client("e2e", "pool", publicClient=False, serviceAccountsEnabled=True, attributes=exchange,
              protocolMappers=TENANT + audience("hugr"))
secret("e2e", "pool", pool)
give(account("e2e", pool), "pool")
# short tokens: the pool renews them while it runs
brief = client("e2e", "pool-brief", publicClient=False, serviceAccountsEnabled=True, protocolMappers=audience("hugr"),
               attributes={"access.token.lifespan": "4"})
secret("e2e", "pool-brief", brief)
give(account("e2e", brief), "pool")
# a client that proves itself by the workload's token: the cluster's issuer federated (Keycloak 26.4+)
certs = f"{CLUSTER}/protocol/openid-connect"
call("POST", "/admin/realms/e2e/identity-provider/instances", {
    "alias": "cluster", "providerId": "oidc", "enabled": True, "hideOnLogin": True,
    "config": {"issuer": CLUSTER, "useJwksUrl": "true", "validateSignature": "true",
               "jwksUrl": f"{certs}/certs".replace(KC, "http://localhost:8080"), "tokenUrl": f"{certs}/token",
               "authorizationUrl": f"{certs}/auth", "clientId": "unused", "clientSecret": "unused",
               "supportsClientAssertions": "true", "supportsClientAssertionReuse": "true"}})
federated = client("e2e", "pool-federated", publicClient=False, serviceAccountsEnabled=True,
                   clientAuthenticatorType="federated-jwt", protocolMappers=TENANT + audience("hugr"),
                   attributes={"jwt.credential.issuer": "cluster", "jwt.credential.sub": subject, **exchange})
give(account("e2e", federated), "pool")
print("realms e2e and cluster are ready")
