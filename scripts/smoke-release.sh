#!/usr/bin/env bash
#
# Check a release archive as a user would install it: unpack it, link it onto
# a PATH, make it read-only, and run the demo workflow.
#
#   scripts/smoke-release.sh dist/fleur-linux-amd64.tar.gz
set -euo pipefail
archive="$(realpath "$1")"
version="$(tr -d '[:space:]' < "$(dirname "$0")/../resources/fleur/version.txt")"
tmp="$(mktemp -d)"
trap 'chmod -R u+w "$tmp"; rm -rf "$tmp"' EXIT
mkdir -p "$tmp"/{fleur,path,home,run}
tar -xzf "$archive" -C "$tmp/fleur" --strip-components=1
ln -s "$tmp"/fleur/bin/* "$tmp/path/"
chmod -R a-w "$tmp/fleur"
export HOME="$tmp/home" PATH="$tmp/path:$PATH"
unset FLEUR_JAR FLEUR_WORKDIR XDG_CACHE_HOME
cd "$tmp/run"

expect() { [[ "$2" == *"$1"* ]] || { echo "smoke: expected '$1' in: $2" >&2; exit 1; }; }
expect "$version" "$(fleur version)"
expect "$version" "$(cwl-runner --version)"
# FLEUR_JAR: a current jar is accepted, one without subcommands is explained
cp "$tmp/fleur/lib/cwl-runner.jar" "$tmp/current.jar"
expect "$version" "$(FLEUR_JAR="$tmp/current.jar" fleur version 2>/dev/null)"
echo old > "$tmp/old.jar"
expect "unset FLEUR_JAR" "$(FLEUR_JAR="$tmp/old.jar" fleur version 2>&1 || true)"
expect "$version" "$(fleur-tui -version)"
fleur run --no-config --no-progress --outdir out "$tmp/fleur/workflows/demo/demo.cwl" --n 2 --min-secs 0 --max-secs 1 > out.json
expect cohort "$(cat out.json)"
[[ -n "$(ls out)" ]]
expect succeeded "$(fleur runs)"
fleur report -o r.html
[[ -s r.html ]]
expect COMPLETED "$(fleur trace)"
expect min_secs "$(fleur inputs "$tmp/fleur/workflows/demo/demo.cwl")"
echo "smoke: ok"
