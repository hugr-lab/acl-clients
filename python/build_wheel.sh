#!/usr/bin/env bash
# The wheel of this machine's platform: the package with the ADBC driver in it (go/libadbc_driver_acl).
#   python/build_wheel.sh [library]     its library, built already; without it, go builds it
set -euo pipefail
LIBRARY="${1:+$(cd "$(dirname "$1")" && pwd)/$(basename "$1")}"
cd "$(dirname "$0")"
case "$(uname -s)" in
Darwin) FILE=libadbc_driver_acl.dylib ;;
Linux) FILE=libadbc_driver_acl.so ;;
*) FILE=adbc_driver_acl.dll ;;
esac
rm -rf build dist
rm -f src/hugr_acl/{libadbc_driver_acl.so,libadbc_driver_acl.dylib,adbc_driver_acl.dll,THIRD-PARTY.md,LICENSE}
trap 'rm -rf build; rm -f "src/hugr_acl/$FILE" src/hugr_acl/{THIRD-PARTY.md,LICENSE}' EXIT # a checkout loads what its manifest names
if [ -n "$LIBRARY" ]; then
	cp "$LIBRARY" "src/hugr_acl/$FILE"
else
	(cd ../go/libadbc_driver_acl && GOWORK=off CGO_ENABLED=1 go build -tags driverlib -buildmode=c-shared -trimpath \
		-ldflags "-s -w" -o "../../python/src/hugr_acl/$FILE" .)
	rm -f src/hugr_acl/*.h
fi
cp ../go/libadbc_driver_acl/THIRD-PARTY.md ../LICENSE src/hugr_acl/
python -m pip wheel -q --no-deps -w dist .
ls dist
