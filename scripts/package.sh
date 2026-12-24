#!/usr/bin/env bash
#
# Build the release archives: dist/fleur-linux-{amd64,arm64}.tar.gz and
# dist/SHA256SUMS. Each holds bin/fleur, the runner (bin/cwl-runner,
# lib/cwl-runner.jar), the terminal view (bin/fleur-tui) and the demo workflow. Needs the Clojure
# CLI and Go. The version comes from resources/fleur/version.txt.
#
#   scripts/package.sh            # both platforms
#   scripts/package.sh amd64      # one
set -euo pipefail
cd "$(dirname "$0")/.."

version="$(tr -d '[:space:]' < resources/fleur/version.txt)"
arches=("$@"); [[ $# -gt 0 ]] || arches=(amd64 arm64)

clojure -T:build uber
rm -rf dist
mkdir -p dist
common="dist/.common/fleur-$version"
mkdir -p "$common"/{bin,lib,licenses/go,workflows}
cp bin/fleur bin/cwl-runner "$common/bin/"
cp "target/cwl-runner-$version-standalone.jar" "$common/lib/cwl-runner.jar"
cp LICENSE "$common/"
cp -R third-party "$common/"
git ls-files workflows/demo | while read -r f; do install -D -m 644 "$f" "$common/$f"; done

# Licences of what the archive bundles
{
  echo "Libraries in lib/cwl-runner.jar, with their licences. Their licence files are"
  echo "in the jar (META-INF/ and the top level). Sources: Maven Central and Clojars"
  echo "under these names, and https://github.com/common-workflow-language/cwljava."
  echo
  clojure -X:deps list
} > "$common/licenses/java-libraries.txt"
(cd tui && go list -deps -f '{{with .Module}}{{if not .Main}}{{.Path}}	{{.Dir}}{{end}}{{end}}' . | sort -u) |
  while IFS=$'\t' read -r mod dir; do
    [[ -n "$mod" ]] || continue
    found=0
    for l in "$dir"/LICENSE* "$dir"/COPYING*; do
      [[ -f "$l" ]] && cp "$l" "$common/licenses/go/${mod//\//_}-$(basename "$l")" && found=1
    done
    [[ $found = 1 ]] || { echo "package.sh: no licence file for $mod" >&2; exit 1; }
  done
cp "$(cd tui && go env GOROOT)/LICENSE" "$common/licenses/go/go-LICENSE"
chmod -R u+w "$common/licenses"

cat > "$common/README.txt" <<EOF
Fleur $version, a Common Workflow Language runner

  bin/fleur        runs, watches and reports on workflows (needs Java 21 or newer)
  bin/cwl-runner   \`fleur run\` under the name other CWL tools expect
  bin/fleur-tui    \`fleur watch\`

Try it from this directory:

  bin/fleur run workflows/demo/demo.cwl --n 8 --min-secs 1 --max-secs 5

Documentation: https://fleur-cwl.github.io/fleur/
Licence: MIT (LICENSE). Bundled code: third-party/ and licenses/.
EOF

for arch in "${arches[@]}"; do
  stage="dist/.$arch"
  mkdir -p "$stage"
  cp -R "$common" "$stage/"
  # static, so it runs on old distributions too
  (cd tui && CGO_ENABLED=0 GOOS=linux GOARCH="$arch" go build -trimpath \
     -ldflags "-s -w -X main.version=$version" -o "../$stage/fleur-$version/bin/fleur-tui" .)
  tar -C "$stage" --owner=0 --group=0 --numeric-owner -czf "dist/fleur-linux-$arch.tar.gz" "fleur-$version"
  rm -rf "$stage"
done
rm -rf dist/.common
(cd dist && sha256sum -- *.tar.gz > SHA256SUMS)
ls -lh dist
