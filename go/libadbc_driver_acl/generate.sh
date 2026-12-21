#!/usr/bin/env bash
# driver.go, utils.c and utils.h are arrow-adbc's own C export (Apache-2.0) with our driver in it: rendered from the
# template of the arrow-adbc release go.mod pins. Run after a bump; CI checks that nothing changes.
set -euo pipefail
cd "$(dirname "$0")"
export GOWORK=off
go mod download github.com/apache/arrow-adbc/go/adbc github.com/apache/arrow-adbc/go/driver
T="$(go list -m -f '{{.Dir}}' github.com/apache/arrow-adbc/go/adbc)/pkg/_tmpl"
H="$(go list -m -f '{{.Dir}}' github.com/apache/arrow-adbc/go/driver)/arrow-adbc/adbc.h"
mkdir -p arrow-adbc
cat "$H" > arrow-adbc/adbc.h
for f in driver.go utils.c utils.h; do
	sed -e 's#{{.Prefix}}#Acl#g' -e 's#{{.PrefixUpper}}#ACL#g' -e 's#{{.Driver}}(mallocator.NewMallocator())#newDriver(mallocator.NewMallocator())#g' \
		-e '/arrow-adbc\/go\/driver\/{{.DriverPkg}}"/d' -e 's#\.\./\.\./arrow-adbc/adbc\.h#arrow-adbc/adbc.h#g' \
		"$T/$f.tmpl" > "$f"
done
if grep -n '{{' driver.go utils.c utils.h; then echo "the template has a new placeholder" >&2; exit 1; fi
gofmt -w driver.go
