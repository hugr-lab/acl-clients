#!/usr/bin/env bash
# The ADBC library of this machine's platform, with the licences of what it links in: build.sh <output folder>
#   LINUX_BASELINE=1    built in manylinux_2_28, so that it loads with any glibc from 2.28 on (docker)
set -euo pipefail
mkdir -p "$1"
out="$(cd "$1" && pwd)"
cd "$(dirname "$0")"
export GOWORK=off CGO_ENABLED=1 GOFLAGS=-buildvcs=false
case "$(uname -s)" in
Darwin) file=libadbc_driver_acl.dylib; export CGO_CFLAGS=-mmacosx-version-min=13.0 CGO_LDFLAGS=-mmacosx-version-min=13.0 ;;
Linux) file=libadbc_driver_acl.so ;;
*) file=adbc_driver_acl.dll ;;
esac
build=(go build -tags driverlib -buildmode=c-shared -trimpath -ldflags "-s -w")
if [ -n "${LINUX_BASELINE:-}" ]; then
	go mod download
	docker run --rm -u "$(id -u):$(id -g)" -v "$(cd ../.. && pwd):/src" -v "$out:/out" -v "$(go env GOROOT):/go:ro" \
		-v "$(go env GOMODCACHE):/mod:ro" -w /src/go/libadbc_driver_acl -e GOWORK -e CGO_ENABLED -e GOFLAGS \
		-e GOMODCACHE=/mod -e GOCACHE=/tmp/cache -e GOPROXY=off -e GOTOOLCHAIN=local -e PATH=/go/bin:/opt/rh/gcc-toolset-14/root/usr/bin:/usr/local/bin:/usr/bin:/bin \
		"quay.io/pypa/manylinux_2_28_$(uname -m)" "${build[@]}" -o "/out/$file" .
	needs="$(objdump -T "$out/$file" | grep -o 'GLIBC_[0-9.]*' | sort -uV | tail -1)"
	[ "$(printf '%s\nGLIBC_2.28\n' "$needs" | sort -V | tail -1)" = GLIBC_2.28 ] || { echo "$file needs $needs" >&2; exit 1; }
else
	"${build[@]}" -o "$out/$file" .
fi
rm -f "$out"/*.h
./licenses.sh "$out/THIRD-PARTY-LICENSES.txt"
