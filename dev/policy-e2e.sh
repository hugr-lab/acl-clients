#!/usr/bin/env bash
# hugr-policy on a real node (spec 020): a node of its own on a port of its own, native users, no IdP.
#
#   ACL_REPO=../duckdb-acl dev/policy-e2e.sh           # BUILD_DIR=<its build/release> for another build
#   ONLY_START=1 dev/policy-e2e.sh                     # the node alone, left running (dev/policy-gitea-e2e.sh's)
#   KEEP=1 dev/policy-e2e.sh                           # leave the node running (the next run takes it down first)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ACL_REPO="${ACL_REPO:-$HERE/../../duckdb-acl}"
DUCKDB="${BUILD_DIR:-$ACL_REPO/build/release}/duckdb"
PORT="${ACL_POLICY_E2E_PORT:-32873}"
[ -x "$DUCKDB" ] || { echo "no duckdb CLI at $DUCKDB - build duckdb-acl (spec 239 or later) first" >&2; exit 1; }
WORK="$HERE/.work/policy-e2e-$PORT"
if [ -f "$WORK/node.pid" ]; then kill "$(cat "$WORK/node.pid")" 2>/dev/null || true; fi
rm -rf "$WORK" && mkdir -p "$WORK/manifests" && chmod 700 "$WORK"
finish() {
	code=$?
	[ -n "${KEEP:-}" ] || { [ -f "$WORK/node.pid" ] && kill "$(cat "$WORK/node.pid")" 2>/dev/null; }
	[ "$code" = 0 ] || { echo "--- the node:"; tail -15 "$WORK/node.log" 2>/dev/null; }
	exit "$code"
}
trap finish EXIT

LIBRARY="$WORK/libadbc_driver_acl.$([ "$(uname)" = Darwin ] && echo dylib || echo so)"
(cd "$HERE/../go/libadbc_driver_acl" &&
	GOWORK=off go build -tags driverlib -buildmode=c-shared -trimpath -o "$LIBRARY" .)
printf 'manifest_version = 1\nname = "acl"\n[Driver]\nentrypoint = "AdbcDriverAclInit"\nshared = "%s"\n' "$LIBRARY" \
	> "$WORK/manifests/acl.toml"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=localhost" \
	-addext "subjectAltName=DNS:localhost,DNS:host.docker.internal,IP:127.0.0.1" -keyout "$WORK/node.key" -out "$WORK/node.crt" 2>/dev/null
for who in owner checker syncer; do openssl rand -hex 12 > "$WORK/$who.secret"; done
cat > "$WORK/node.sql" <<SQL
SET GLOBAL secret_directory = '$WORK/secrets';
CREATE TABLE orders AS SELECT i AS id, 'c' || i AS customer, i * 10 AS amount FROM range(10) t(i);
ATTACH ':memory:' AS store;
SELECT acl_use_db('store', 'acl', true);
SET GLOBAL acl_allow_anonymous_admin = true;
ACL ADMIN CREATE VIRTUAL CATALOG sales;
ACL ADMIN CREATE POLICY SET model CONTAINS (objects) IN (CATALOG sales);
ACL ADMIN CREATE POLICY SET access CONTAINS (roles, grants) IN (CATALOG sales);
ACL ADMIN CREATE ROLE owner;
ACL ADMIN CREATE ROLE checker;
ACL ADMIN CREATE ROLE syncer;
ACL ADMIN GRANT ADMIN policy TO ROLE owner;
ACL ADMIN GRANT PLAN ON POLICY SET model TO ROLE checker;
ACL ADMIN GRANT PLAN ON POLICY SET access TO ROLE checker;
ACL ADMIN GRANT SYNC ON POLICY SET model TO ROLE syncer;
ACL ADMIN GRANT SYNC ON POLICY SET access TO ROLE syncer;
ACL ADMIN GRANT SOURCE memory TO ROLE syncer;
ACL ADMIN GRANT SOURCE memory TO ROLE checker;
ACL ADMIN CREATE USER owner PASSWORD '$(cat "$WORK/owner.secret")' ROLES (owner);
ACL ADMIN CREATE USER checker PASSWORD '$(cat "$WORK/checker.secret")' ROLES (checker);
ACL ADMIN CREATE USER syncer PASSWORD '$(cat "$WORK/syncer.secret")' ROLES (syncer);
SET GLOBAL acl_allow_anonymous_admin = false;
SELECT acl_flight_serve('grpc+tls://127.0.0.1:$PORT', '$WORK/node.crt', '$WORK/node.key');
SELECT 'policy-node-up' AS s;
SQL
chmod 600 "$WORK/node.sql"
mkfifo "$WORK/admin"
env -u AI_AGENT -u CLAUDECODE "$DUCKDB" -unsigned <> "$WORK/admin" > "$WORK/node.log" 2>&1 &
echo $! > "$WORK/node.pid"
cat "$WORK/node.sql" > "$WORK/admin"
for _ in $(seq 1 120); do grep -q "policy-node-up" "$WORK/node.log" && break; sleep 0.25; done
grep -q "policy-node-up" "$WORK/node.log" || { echo "the node did not start" >&2; exit 1; }
if [ -n "${ONLY_START:-}" ]; then
	KEEP=1
	exit 0
fi
ADBC_DRIVER_PATH="$WORK/manifests" PYTHONPATH="$HERE/../python/src" ACL_E2E_WORK="$WORK" \
	HUGR_POLICY_NODE="grpc+tls://localhost:$PORT" python3 "$HERE/policy_e2e.py"
