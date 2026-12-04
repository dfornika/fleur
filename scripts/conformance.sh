#!/usr/bin/env bash
#
# conformance.sh - run the CWL v1.2 conformance suite against Fleur.
#
# Usage: scripts/conformance.sh [extra cwltest args...]
#   e.g. scripts/conformance.sh --tags required
#        scripts/conformance.sh -n 1-20
#        BUILD=0 scripts/conformance.sh        # skip rebuilding the uberjar
#
# Requirements: python3 + `pip install cwltest`, Java, Clojure CLI, git.
#
# Results go to target/conformance/:
#   junit.xml    per-test results
#   errors.txt   most common failure messages (to pick work)
#   passing.txt  sorted list of passing test ids
#   summary.txt  pass counts per tag
# and a diff against conformance/passing.txt (the committed baseline) is
# printed: newly passing tests and regressions. Promote with:
#   cp target/conformance/passing.txt conformance/passing.txt
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
suite_rev="${CWL_SUITE_REV:-8310c7c8805d6009695afa8456e1a79ed1ae4415}"
suite_dir="${CWL_SUITE_DIR:-$repo/target/cwl-v1.2}"
out="$repo/target/conformance"
jobs="${JOBS:-$(nproc 2>/dev/null || echo 4)}"
timeout="${TIMEOUT:-120}"

command -v cwltest >/dev/null || { echo "cwltest not found: pip install cwltest" >&2; exit 1; }

# Build first: the build cleans target/, where the suite is cached.
if [[ "${BUILD:-1}" != "0" ]]; then
  (cd "$repo" && clojure -T:build uber >/dev/null)
fi

if [[ ! -d "$suite_dir/.git" ]]; then
  git clone -q https://github.com/common-workflow-language/cwl-v1.2.git "$suite_dir"
fi
if [[ "$(git -C "$suite_dir" rev-parse HEAD)" != "$suite_rev" ]]; then
  git -C "$suite_dir" fetch -q origin "$suite_rev" || git -C "$suite_dir" fetch -q origin
  git -C "$suite_dir" checkout -q "$suite_rev"
fi


rm -rf "$out" && mkdir -p "$out"
cd "$suite_dir"
set +e
cwltest --test conformance_tests.yaml \
        --tool "$repo/bin/cwl-runner" \
        -j "$jobs" --timeout "$timeout" \
        --junit-xml "$out/junit.xml" \
        "$@" > "$out/cwltest.log" 2>&1
status=$?
set -e
tail -1 "$out/cwltest.log"

python3 - "$out" <<'PY'
import collections, os, re, sys, xml.etree.ElementTree as ET
out = sys.argv[1]
root = ET.parse(os.path.join(out, "junit.xml")).getroot()
passing, tags, errors = [], collections.defaultdict(lambda: [0, 0]), collections.Counter()
for tc in root.iter("testcase"):
    tid = tc.get("file")
    ok = not any(c.tag in ("failure", "error", "skipped") for c in tc)
    if ok:
        passing.append(tid)
    for t in ["all"] + [t.strip() for t in (tc.get("class") or "").split(",") if t.strip()]:
        tags[t][0] += ok; tags[t][1] += 1
    if not ok:
        err = tc.findtext("system-err") or ""
        m = re.findall(r"cwl-runner error: (.*)", err)
        msg = m[-1] if m else ("(no cwl-runner error; wrong output or timeout)")
        errors[re.sub(r"(/[^\s:'\"]+)+", "<path>", msg)[:140]] += 1
open(os.path.join(out, "passing.txt"), "w").write("".join(p + "\n" for p in sorted(passing)))
lines = [f"{t:<36} {p:>4}/{n:<4} {100*p//n:>3}%" for t, (p, n) in sorted(tags.items(), key=lambda kv: (kv[0] != "all", kv[0]))]
open(os.path.join(out, "summary.txt"), "w").write("\n".join(lines) + "\n")
top = [f"{n:>4}  {m}" for m, n in errors.most_common(25)]
open(os.path.join(out, "errors.txt"), "w").write("\n".join(top) + "\n")
print("\n".join(lines)); print("--- most common failure messages (target/conformance/errors.txt):"); print("\n".join(top[:10]))
PY

base="$repo/conformance/passing.txt"
if [[ -f "$base" ]]; then
  newly="$(comm -13 "$base" "$out/passing.txt")"
  lost="$(comm -23 "$base" "$out/passing.txt")"
  echo "--- newly passing: $(grep -c . <<<"$newly" || true)"; [[ -n "$newly" ]] && echo "$newly"
  echo "--- regressions:   $(grep -c . <<<"$lost" || true)"; [[ -n "$lost" ]] && echo "$lost"
fi
exit 0
