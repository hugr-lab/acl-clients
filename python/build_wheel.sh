#!/usr/bin/env bash
# The wheel of this machine's platform: the package with the ADBC driver in it (go/libadbc_driver_acl).
#   python/build_wheel.sh [library]     its library, built already (with THIRD-PARTY-LICENSES.txt beside it); without it,
#                                       go builds both. WHEEL_PLATFORM: the platform the library was built for
set -euo pipefail
LIBRARY="${1:+$(cd "$(dirname "$1")" && pwd)/$(basename "$1")}"
cd "$(dirname "$0")"
case "$(uname -s)" in
Darwin) FILE=libadbc_driver_acl.dylib ;;
Linux) FILE=libadbc_driver_acl.so ;;
*) FILE=adbc_driver_acl.dll ;;
esac
rm -rf build dist
rm -f src/hugr_acl/{libadbc_driver_acl.so,libadbc_driver_acl.dylib,adbc_driver_acl.dll,THIRD-PARTY.md,THIRD-PARTY-LICENSES.txt,LICENSE}
trap 'rm -rf build; rm -f "src/hugr_acl/$FILE" src/hugr_acl/{THIRD-PARTY.md,THIRD-PARTY-LICENSES.txt,LICENSE}' EXIT # a checkout loads what its manifest names
if [ -z "$LIBRARY" ]; then
	../go/libadbc_driver_acl/build.sh ../go/dist
	LIBRARY="../go/dist/$FILE"
fi
cp "$LIBRARY" "src/hugr_acl/$FILE"
cp "$(dirname "$LIBRARY")/THIRD-PARTY-LICENSES.txt" src/hugr_acl/
cp ../go/libadbc_driver_acl/THIRD-PARTY.md ../LICENSE src/hugr_acl/
python -m pip wheel -q --no-deps -w dist .
ls dist
