#!/usr/bin/env bash
# examples/policy on a Gitea with two runners and a node (spec 020). Everything it starts is its own and goes at its end.
#
#   ACL_REPO=../duckdb-acl dev/policy-gitea-e2e.sh     # BUILD_DIR=<its build/release> for another build
#   KEEP=1 dev/policy-gitea-e2e.sh                     # leave it running: http://localhost:32876
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export ACL_POLICY_E2E_PORT=32874
NODE="$HERE/.work/policy-e2e-$ACL_POLICY_E2E_PORT"
WORK="$HERE/.work/policy-gitea-e2e"
NAMES=(policy-e2e-gitea policy-e2e-plan policy-e2e-sync)
down() {
	docker rm -f "${NAMES[@]}" >/dev/null 2>&1 || true
	docker network rm policy-e2e >/dev/null 2>&1 || true
}
finish() {
	code=$?
	if [ -z "${KEEP:-}" ]; then
		down
		[ -f "$NODE/node.pid" ] && kill "$(cat "$NODE/node.pid")" 2>/dev/null
	fi
	exit "$code"
}
trap finish EXIT
down
rm -rf "$WORK" && mkdir -p "$WORK/image" "$HERE/.work/go-linux" && chmod 700 "$WORK"
ONLY_START=1 "$HERE/policy-e2e.sh" &
NODE_START=$!

echo "building the runner's image"
VERSION="$(sed -n 's/^go //p' "$HERE/../go/go.mod")"
ARCH="$(docker info --format '{{.Architecture}}')" # images of this machine's kind, whatever was pulled before
export DOCKER_DEFAULT_PLATFORM="linux/$ARCH"
docker run --rm -u "$(id -u):$(id -g)" -v "$HERE/..:/src:ro" -v "$WORK:/out" -v "$HERE/.work/go-linux:/kept" \
	-w /src/go/libadbc_driver_acl -e GOWORK=off -e GOFLAGS="-buildvcs=false -modcacherw" -e GOCACHE=/kept/cache \
	-e GOMODCACHE=/kept/mod "golang:${VERSION%.*}-bookworm" \
	go build -tags driverlib -buildmode=c-shared -trimpath -o /out/libadbc_driver_acl.so .
cp -r "$HERE/../python" "$WORK/python" && cp "$WORK/libadbc_driver_acl.so" "$WORK/python/src/hugr_acl/"
(cd "$WORK/python" && WHEEL_PLATFORM="linux_$ARCH" python3 -m pip wheel -q --no-deps -w "$WORK/image" .)
cp "$HERE/../examples/policy/gitea-runner/config.yaml" "$WORK/image/"
WHEEL="$(basename "$WORK"/image/*.whl)"
sed "s|^ARG HUGR_ACL=.*|COPY $WHEEL /tmp/\nARG HUGR_ACL=\"/tmp/$WHEEL[policy]\"|" \
	"$HERE/../examples/policy/gitea-runner/Dockerfile" > "$WORK/image/Dockerfile"
docker build -q -t policy-e2e-runner "$WORK/image" >/dev/null
wait "$NODE_START"

docker network create policy-e2e >/dev/null
docker run -d --name policy-e2e-gitea --network policy-e2e -p 127.0.0.1:32876:3000 \
	-e GITEA__security__INSTALL_LOCK=true -e GITEA__server__ROOT_URL=http://policy-e2e-gitea:3000/ \
	-e GITEA__database__DB_TYPE=sqlite3 -e GITEA__log__LEVEL=Warn gitea/gitea:28.5.0-rootless >/dev/null
for _ in $(seq 1 60); do curl -fsS -o /dev/null http://localhost:32876/api/healthz 2>/dev/null && break; sleep 1; done
ACL_E2E_NODE="$NODE" ACL_E2E_WORK="$WORK" python3 "$HERE/policy_gitea_e2e.py"
