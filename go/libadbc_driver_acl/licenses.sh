#!/usr/bin/env bash
# The licences of what the library links in, for the target `go env` names: the text of every module's licence and
# notice files, and Go's own. A module without one fails. Usage: licenses.sh <output file>
set -euo pipefail
out="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
cd "$(dirname "$0")"
export GOWORK=off CGO_ENABLED=1
{
	echo "The ADBC driver of duckdb-acl links these works in; each keeps its licence, below."
	printf '\n===== Go (%s) =====\n\n' "$(go env GOVERSION)"
	root="$(go env GOROOT)"
	cat "$root/LICENSE" 2>/dev/null || cat "$root/../LICENSE" # Homebrew keeps it one up
} > "$out"
modules="$(go list -deps -tags driverlib -f '{{with .Module}}{{if not .Main}}{{.Path}} {{.Version}} {{.Dir}}{{end}}{{end}}' . | tr '\\' '/' | sort -u)"
count=0
while read -r path version dir; do
	case "$path" in github.com/hugr-lab/acl-clients/*) continue ;;
	# arrow-adbc's module without its repository's licence in it: the licence is the sibling module's
	github.com/apache/arrow-adbc/go/driver) dir="$(go list -m -f '{{.Dir}}' github.com/apache/arrow-adbc/go/adbc | tr '\\' '/')" ;;
	esac
	files="$(find "$dir" -maxdepth 1 -type f \( -iname 'licen[cs]e*' -o -iname 'copying*' -o -iname 'notice*' \) | sort)"
	if [ -z "$files" ]; then
		echo "licenses: $path $version has no licence file" >&2
		exit 1
	fi
	printf '\n===== %s %s =====\n' "$path" "$version" >> "$out"
	while read -r f; do printf '\n' >> "$out"; cat "$f" >> "$out"; done <<<"$files"
	count=$((count + 1))
done <<<"$modules"
echo "licenses: $count modules -> $out"
