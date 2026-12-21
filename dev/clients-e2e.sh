#!/usr/bin/env bash
# The Go pool, the ADBC driver and its C library against a real node and Keycloak (specs 018, 019). Everything it
# starts is its own - a Keycloak container, a node, their ports - and goes at its end.
#
#   ACL_REPO=../duckdb-acl dev/clients-e2e.sh          # BUILD_DIR=<its build/release> for another build
#   ONLY_START=1 dev/clients-e2e.sh                    # the stand alone, left running
#   HTTPFS_EXT=<path>                                  # a node built without httpfs reads no issuer: name one to load
#   KEEP=1 dev/clients-e2e.sh                          # leave them running (the next run takes them down first)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ACL_REPO="${ACL_REPO:-$HERE/../../duckdb-acl}"
DUCKDB="${BUILD_DIR:-$ACL_REPO/build/release}/duckdb"
PORT="${ACL_CLIENTS_E2E_PORT:-32871}"
KC_PORT="${ACL_CLIENTS_E2E_KC_PORT:-18071}"
KC_NAME="acl-clients-e2e-keycloak-$KC_PORT"
export KC="http://localhost:$KC_PORT"
[ -x "$DUCKDB" ] || { echo "no duckdb CLI at $DUCKDB - build duckdb-acl (spec 223 or later) first" >&2; exit 1; }
LINKED="$(env -u AI_AGENT -u CLAUDECODE "$DUCKDB" -noheader -list -c "SELECT installed FROM duckdb_extensions() WHERE extension_name = 'httpfs'")"
if [ -z "${HTTPFS_EXT:-}" ] && [ "$LINKED" != true ]; then
	echo "this duckdb has no httpfs, so it cannot read an issuer's keys: name one with HTTPFS_EXT" >&2
	exit 1
fi
HTTPFS_LOAD="LOAD httpfs;"
[ -z "${HTTPFS_EXT:-}" ] || HTTPFS_LOAD="LOAD '$HTTPFS_EXT';"
WORK="$HERE/.work/clients-e2e-$PORT"
if [ -f "$WORK/node.pid" ]; then kill "$(cat "$WORK/node.pid")" 2>/dev/null || true; fi
rm -rf "$WORK" && mkdir -p "$WORK" && chmod 700 "$WORK"
finish() {
	code=$?
	if [ -z "${KEEP:-}" ]; then
		[ -f "$WORK/node.pid" ] && kill "$(cat "$WORK/node.pid")" 2>/dev/null
		docker rm -f "$KC_NAME" >/dev/null 2>&1
	fi
	[ "$code" = 0 ] || { echo "--- the node:"; tail -15 "$WORK/node.log" 2>/dev/null; }
	exit "$code"
}
trap finish EXIT

echo "building the clients, starting Keycloak"
export GOWORK=off
(cd "$HERE/../go/libadbc_driver_acl" && go build -tags driverlib -buildmode=c-shared -trimpath \
	-o "$WORK/libadbc_driver_acl.$([ "$(uname)" = Darwin ] && echo dylib || echo so)" .) &
BUILD_PID=$!
docker rm -f "$KC_NAME" >/dev/null 2>&1 || true
KC_ADMIN_PASSWORD="$(openssl rand -hex 16)"
export KC_ADMIN_PASSWORD
KC_BOOTSTRAP_ADMIN_PASSWORD="$KC_ADMIN_PASSWORD" docker run -d --name "$KC_NAME" -p "127.0.0.1:$KC_PORT:8080" \
	-e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD \
	"${KEYCLOAK_IMAGE:-quay.io/keycloak/keycloak:26.8.1}" start-dev >/dev/null
python3 "$HERE/clients_e2e_kc.py" "$WORK"
wait "$BUILD_PID"

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=localhost" \
	-addext "subjectAltName=DNS:localhost,IP:127.0.0.1" -keyout "$WORK/node.key" -out "$WORK/node.crt" 2>/dev/null
openssl rand -hex 12 > "$WORK/native.secret"
cat > "$WORK/node.sql" <<SQL
SET GLOBAL secret_directory = '$WORK/secrets';
$HTTPFS_LOAD
SET GLOBAL acl_jwks_locations = 'https://, $KC/';
CREATE TABLE orders AS SELECT i AS id, CASE WHEN i % 2 = 0 THEN 'acme' ELSE 'globex' END AS tenant, i * 10 AS amount
    FROM range(10) t(i);
CREATE TABLE big AS SELECT i AS id, repeat('x', 200) AS pad FROM range(2000000) t(i);
ATTACH ':memory:' AS store;
SELECT acl_use_db('store', 'acl', true);
SET GLOBAL acl_allow_anonymous_admin = true;
ACL ADMIN CREATE VIRTUAL CATALOG sales;
ACL ADMIN CREATE VIRTUAL TABLE sales.orders AS memory.main.orders;
ACL ADMIN CREATE VIRTUAL TABLE sales.big AS memory.main.big;
ACL ADMIN CREATE ROLE analyst;
ACL ADMIN CREATE ROLE outsider;
ACL ADMIN CREATE ROLE pool;
ACL ADMIN GRANT CATALOG sales TO ROLE analyst WITH (select) MAIN;
ACL ADMIN GRANT TABLE sales.orders TO ROLE analyst WITH (select, insert, delete) RLS (tenant = acl_claim('tenant'));
ACL ADMIN ALTER ROLE pool SET ACT FOR ROLES (analyst);
ACL ADMIN CREATE ISSUER platform URL '$KC/realms/e2e';
ACL ADMIN CREATE CLIENT people ISSUER platform AUDIENCES ('hugr') ROLES FROM ('realm_access.roles') UNMAPPED AS ROLE
    ATTRIBUTES (tenant = 'tenant') CLIENT ID 'desktop' FLOWS (password, device);
ACL ADMIN CREATE ISSUER cluster URL '$KC/realms/cluster';
ACL ADMIN CREATE CLIENT mcp ISSUER cluster AUDIENCES ('hugr') REQUIRE (sub = '$(cat "$WORK/workload.sub")')
    ROLES CONSTANT ('pool');
ACL ADMIN CREATE USER nativepool PASSWORD '$(cat "$WORK/native.secret")' ROLES (pool);
SET GLOBAL acl_allow_anonymous_admin = false;
SELECT acl_flight_serve('grpc+tls://127.0.0.1:$PORT', '$WORK/node.crt', '$WORK/node.key');
SELECT 'e2e-node-up' AS s;
SQL
chmod 600 "$WORK/node.sql"
mkfifo "$WORK/admin"
env -u AI_AGENT -u CLAUDECODE "$DUCKDB" -unsigned <> "$WORK/admin" > "$WORK/node.log" 2>&1 &
echo $! > "$WORK/node.pid"
cat "$WORK/node.sql" > "$WORK/admin" # the node holds both ends, so it reads its administrator until it is ended
for _ in $(seq 1 120); do grep -q "e2e-node-up" "$WORK/node.log" && break; sleep 0.25; done
grep -q "e2e-node-up" "$WORK/node.log" || { echo "the node did not start" >&2; exit 1; }

export ACL_E2E_WORK="$WORK" ACL_E2E_URI="grpc+tls://localhost:$PORT" ACL_E2E_KC="$KC"
if [ -n "${ONLY_START:-}" ]; then
	KEEP=1
	echo "left running: $ACL_E2E_URI, $KC, $WORK"
	exit 0
fi
echo "--- Go"
(cd "$HERE/../go" && go test -count=1 -timeout 3m -tags e2e ./e2e)
echo "--- Python over the C library"
python3 "$HERE/clients_e2e_driver.py"
echo "--- the Python pool"
ADBC_DRIVER_PATH="$WORK/manifests" PYTHONPATH="$HERE/../python/src" python3 "$HERE/clients_e2e_python.py"
echo "--- the Java pool"
(cd "$HERE/../jdbc" && mvn -B -q test -Dtest=AclPoolE2ETest)
if [ -n "${KEEP:-}" ]; then
	echo "left running: $ACL_E2E_URI, $KC, $WORK"
fi
