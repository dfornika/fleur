#!/usr/bin/env bash
#
# Build Fleur from this checkout and put `fleur`, `cwl-runner` and `fleur-tui`
# on the PATH, as links into the checkout. Run it again after `git pull`.
# Needs the Clojure CLI, and Go for the terminal view.
#
#   scripts/install.sh            # links in ~/.local/bin
#   scripts/install.sh DIR        # links in DIR
set -euo pipefail

case "${1:-}" in
  -h|--help) sed -n '3,8s/^# \{0,1\}//p' "$0"; exit 0 ;;
  -*) echo "install.sh: unknown option $1" >&2; exit 2 ;;
esac
bindir="${1:-$HOME/.local/bin}"
mkdir -p "$bindir"
bindir="$(cd "$bindir" && pwd)"
cd "$(dirname "$0")/.."
repo="$(pwd)"
version="$(tr -d '[:space:]' < resources/fleur/version.txt)"

command -v clojure >/dev/null || {
  echo "install.sh: needs the Clojure CLI: https://clojure.org/guides/install_clojure" >&2
  exit 1
}
# Go is often unpacked in one of these without being on the PATH
PATH="$PATH:/usr/local/go/bin:$HOME/.local/go/bin"

echo "Building the runner ..."
clojure -T:build uber

programs=(bin/fleur bin/cwl-runner)
if command -v go >/dev/null; then
  echo "Building the terminal view ..."
  (cd tui && go build -ldflags "-X main.version=$version" -o ../target/fleur-tui .)
  programs+=(target/fleur-tui)
else
  echo "Go not found: skipping the terminal view (fleur watch). https://go.dev/dl/" >&2
fi

for program in "${programs[@]}"; do
  link="$bindir/$(basename "$program")"
  # replace links only: a real file may be another tool's, e.g. cwltool's cwl-runner
  if [[ -e "$link" && ! -L "$link" ]]; then
    echo "Left $link alone: it is not a link. Remove it to install Fleur's." >&2
  else
    ln -sfn "$repo/$program" "$link"
  fi
done

echo "Installed Fleur $version in $bindir, from $repo"
if [[ -n "${FLEUR_JAR:-}" ]]; then
  echo "Warning: FLEUR_JAR is set, so this jar runs instead of the one just built:" >&2
  echo "  $FLEUR_JAR" >&2
  echo "Unset it, and remove the line that sets it, e.g. from ~/.bashrc." >&2
fi
case ":$PATH:" in
  *":$bindir:"*) ;;
  *) echo "$bindir is not on your PATH. Add it with:  export PATH=\"$bindir:\$PATH\"" ;;
esac
