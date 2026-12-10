#!/usr/bin/env bash
# The dev secrets service for a cluster node (duckdb-acl spec 082): tresor-server on 127.0.0.1:8443 over plain http
# (loopback only), its state in SQLite and its key in .work/tresor, trusting the `acl-dev` realm. The node logs in as
# the confidential client `acl-node` (client credentials), which this script makes in Keycloak: an audience mapper
# for `duckdb-secrets`, the `client_id` claim that marks a service's token, the realm role `acl_node`, and - as the
# platform has it (hugr-platform's demo, the owner 2026-10-18) - membership of the group `acl-nodes`, the nodes'
# principal: every node's identity is in it and the nodes' secrets are granted to it. The nodes' group is an
# administrator of the type `acl_user` (tresor-server v0.10.0, its spec 042): it writes the native users the nodes
# write as themselves (duckdb-acl spec 192) and grants nothing; the nodes read them by the service's use-by-type rule
# (duckdb-acl spec 208), which this script sets at every start as the stand's administrator - the confidential client
# `acl-stand-admin`, an administrator of every secret of the realm, as the platform's hugr-init is.
# Then `ACL_TRESOR=127.0.0.1:8443 ACL_CLUSTER=1 dev/node.sh` attaches it. Holds the service until Ctrl+C.
#
#   TRESOR_SERVER=../tresor-server/tresor-server dev/tresor.sh      # a binary; else built from ../../tresor-server
#   ACL_REPO=<duckdb-acl checkout> dev/tresor.sh                    # from a worktree, where ../../duckdb-acl is not
# The type administrator needs tresor-server v0.10.0 or later: an older binary refuses the configuration. Remove
# .work/tresor/tresor-server to have it built again.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ACL_REPO="${ACL_REPO:-$HERE/../../duckdb-acl}"
WORK="$HERE/.work/tresor"
mkdir -p "$WORK"
env_get() { grep -E "^$1=" "$ACL_REPO/.env" 2>/dev/null | head -1 | cut -d= -f2-; }
KC="http://${KEY_CLOAK_HOST:-$(env_get KEY_CLOAK_HOST)}:${KEY_CLOAK_PORT:-$(env_get KEY_CLOAK_PORT)}"
REALM="${ACL_KC_REALM:-acl-dev}"
ISSUER="${ACL_KEYCLOAK:-http://localhost:18070/realms/$REALM}"
LISTEN="${ACL_TRESOR_LISTEN:-127.0.0.1:8443}"
AUDIENCE=duckdb-secrets
NODES_GROUP="${ACL_NODES_GROUP:-acl-nodes}"

TOKEN=$(curl -sf -d grant_type=password -d client_id=admin-cli \
	-d "username=${KEY_CLOAK_ADMIN_USER:-$(env_get KEY_CLOAK_ADMIN_USER)}" \
	-d "password=${KEY_CLOAK_ADMIN_PASS:-$(env_get KEY_CLOAK_ADMIN_PASS)}" \
	"$KC/realms/master/protocol/openid-connect/token" | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])')
AUTH="Authorization: Bearer $TOKEN"
json() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)"; }

# a service's client: client credentials only; its tokens carry the service's audience and `client_id` (and `groups`)
service_client() {
	local code
	code=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$KC/admin/realms/$REALM/clients" -H "$AUTH" \
		-H "Content-Type: application/json" -d '{
	"clientId":"'"$1"'","publicClient":false,"serviceAccountsEnabled":true,
	"standardFlowEnabled":false,"directAccessGrantsEnabled":false,
	"protocolMappers":[
		{"name":"audience '"$AUDIENCE"'","protocol":"openid-connect","protocolMapper":"oidc-audience-mapper",
		 "config":{"included.custom.audience":"'"$AUDIENCE"'","access.token.claim":"true","id.token.claim":"false"}},
		{"name":"client_id","protocol":"openid-connect","protocolMapper":"oidc-usersessionmodel-note-mapper",
		 "config":{"user.session.note":"client_id","claim.name":"client_id","jsonType.label":"String",
		  "access.token.claim":"true","id.token.claim":"false"}},
		{"name":"groups","protocol":"openid-connect","protocolMapper":"oidc-group-membership-mapper",
		 "config":{"claim.name":"groups","full.path":"false","access.token.claim":"true","id.token.claim":"false"}}]}')
	echo "  client $1 (client credentials, audience $AUDIENCE): $([ "$code" = 201 ] && echo created || echo "exists ($code)")"
}

# the node's client
service_client acl-node
CID=$(curl -sf "$KC/admin/realms/$REALM/clients?clientId=acl-node" -H "$AUTH" | json 'd[0]["id"]')
curl -s -o /dev/null -X POST "$KC/admin/realms/$REALM/roles" -H "$AUTH" -H "Content-Type: application/json" \
	-d '{"name":"acl_node"}'
ROLE=$(curl -sf "$KC/admin/realms/$REALM/roles/acl_node" -H "$AUTH")
SA=$(curl -sf "$KC/admin/realms/$REALM/clients/$CID/service-account-user" -H "$AUTH" | json 'd["id"]')
curl -sf -o /dev/null -X POST "$KC/admin/realms/$REALM/users/$SA/role-mappings/realm" -H "$AUTH" \
	-H "Content-Type: application/json" -d "[$ROLE]"
# a client made before the group existed gets the groups mapper too
curl -sf "$KC/admin/realms/$REALM/clients/$CID/protocol-mappers/models" -H "$AUTH" | json '"\n".join(m["name"] for m in d)' |
	grep -qx groups || curl -sf -o /dev/null -X POST "$KC/admin/realms/$REALM/clients/$CID/protocol-mappers/models" \
	-H "$AUTH" -H "Content-Type: application/json" -d '{"name":"groups","protocol":"openid-connect",
	"protocolMapper":"oidc-group-membership-mapper",
	"config":{"claim.name":"groups","full.path":"false","access.token.claim":"true","id.token.claim":"false"}}'
curl -s -o /dev/null -X POST "$KC/admin/realms/$REALM/groups" -H "$AUTH" -H "Content-Type: application/json" \
	-d '{"name":"'"$NODES_GROUP"'"}'
GID=$(curl -sf "$KC/admin/realms/$REALM/groups?search=$NODES_GROUP&exact=true" -H "$AUTH" | json 'd[0]["id"]')
curl -sf -o /dev/null -X PUT "$KC/admin/realms/$REALM/users/$SA/groups/$GID" -H "$AUTH"
NODES_PRINCIPAL="group:$NODES_GROUP"
echo "  group $NODES_GROUP: acl-node's service account in it (the nodes' principal)"
curl -sf "$KC/admin/realms/$REALM/clients/$CID/client-secret" -H "$AUTH" | json 'd["value"]' > "$WORK/acl-node.secret"
chmod 600 "$WORK/acl-node.secret"
echo "  role acl_node on acl-node's service account; its secret in $WORK/acl-node.secret"

# the stand's administrator of the service: sets the use rule below, nothing else runs as it
service_client acl-stand-admin
ADMIN_CID=$(curl -sf "$KC/admin/realms/$REALM/clients?clientId=acl-stand-admin" -H "$AUTH" | json 'd[0]["id"]')
curl -sf "$KC/admin/realms/$REALM/clients/$ADMIN_CID/client-secret" -H "$AUTH" | json 'd["value"]' > "$WORK/admin.secret"
chmod 600 "$WORK/admin.secret"

# the key-encryption key, made once (32 bytes, base64)
[ -f "$WORK/kek" ] || { openssl rand -base64 32 > "$WORK/kek"; chmod 600 "$WORK/kek"; }
cat > "$WORK/server.yaml" <<YAML
listen: $LISTEN
public_url: http://$LISTEN
state: {kind: sqlite, path: $WORK/state.db}
keys: {kind: local, key_file: $WORK/kek}
issuers:
  - issuer: $ISSUER
    audience: $AUDIENCE
    service_flows: [client_credentials]
    roles_claim: realm_access.roles
    groups_claim: groups
    service: {claim: client_id}
policy:
  # the nodes write native users as themselves (duckdb-acl spec 192): an administrator of the type acl_user, which
  # grants nothing - their use is the type's rule set below (duckdb-acl spec 208). Never an administrator of every
  # secret: a statement under a client's session goes through its delegation, never as the node
  admins:
    - {principal: client:acl-stand-admin, issuer: $ISSUER}
    - principal: $NODES_PRINCIPAL
      issuer: $ISSUER
      types: [acl_user]
  actors:
    - {principal: client:acl-node, verbs: [use]}
YAML

SERVER="${TRESOR_SERVER:-$WORK/tresor-server}"
if [ ! -x "$SERVER" ]; then
	(cd "$HERE/../../tresor-server" && GOWORK=off go build -o "$SERVER" ./cmd/tresor-server)
fi
echo "tresor: http://$LISTEN (issuer $ISSUER, audience $AUDIENCE)"
"$SERVER" -config "$WORK/server.yaml" &
PID=$!
trap 'kill "$PID" 2>/dev/null' INT TERM
for _ in $(seq 60); do
	curl -sf -o /dev/null "http://$LISTEN/readyz" && break
	kill -0 "$PID" 2>/dev/null || { wait "$PID"; exit 1; }
	sleep 0.5
done
# the use-by-type rule (tresor-server spec 042): the nodes use every acl_user secret, existing and new - a policy
# kept in the service's state, set again at every start (the same rule)
ADMIN_TOKEN=$(curl -sf -d grant_type=client_credentials -d client_id=acl-stand-admin \
	--data-urlencode "client_secret=$(cat "$WORK/admin.secret")" "$ISSUER/protocol/openid-connect/token" |
	json 'd["access_token"]')
curl -sf -o /dev/null -X PUT "http://$LISTEN/admin/v1/types/acl_user/grants/nodes" \
	-H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json" \
	-d '{"principal": "'"$NODES_PRINCIPAL"'", "verbs": ["use"]}'
echo "  use of every acl_user secret: $NODES_PRINCIPAL"
wait "$PID"
