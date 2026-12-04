#!/usr/bin/env bash
#
# conformance.sh - run the CWL v1.2 conformance suite against Fleur.
#
# Usage: scripts/conformance.sh [extra cwltest args...]
#   e.g. scripts/conformance.sh --tags required
#        scripts/conformance.sh -n 1-20
#        BUILD=0 scripts/conformance.sh        # skip rebuilding the uberjar
#        RUNNER_ARGS="--container-engine apptainer" scripts/conformance.sh --tags docker
#                                              # extra cwl-runner flags (word-split)
#
# Requirements: python3 + `pip install cwltest`, Java, Clojure CLI, git.
#
# Results go to target/conformance/:
#   junit.xml    per-test results (stdout/stderr per test)
#   badges/      cwltest's per-tag pass/fail lists (source of truth)
#   errors.txt   most common failure messages (to pick work)
#   passing.txt  sorted list of passing test ids
#   summary.txt  pass counts per tag
# and a diff against conformance/passing.txt (the committed baseline) is
# printed: newly passing tests and regressions. Promote with:
#   cp target/conformance/passing.txt conformance/passing.txt
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
suite_rev="${CWL_SUITE_REV:-8310c7c8805d6009695afa8456e1a79ed1ae4415}"
suite_dir="${CWL_SUITE_DIR:-$repo/.conformance/cwl-v1.2}"   # outside target/: the build cleans target/
out="$repo/target/conformance"
jobs="${JOBS:-$(nproc 2>/dev/null || echo 4)}"
timeout="${TIMEOUT:-120}"

command -v cwltest >/dev/null || { echo "cwltest not found: pip install cwltest" >&2; exit 1; }

if [[ "${BUILD:-1}" != "0" ]]; then
  (cd "$repo" && clojure -T:build uber >/dev/null)
fi

# Warm the AppCDS archive once (bin/cwl-runner) so parallel test runs share it.
"$repo/bin/cwl-runner" --version >/dev/null 2>&1 || true

if [[ ! -d "$suite_dir/.git" ]]; then
  git clone -q https://github.com/common-workflow-language/cwl-v1.2.git "$suite_dir"
fi
if [[ "$(git -C "$suite_dir" rev-parse HEAD)" != "$suite_rev" ]]; then
  git -C "$suite_dir" fetch -q origin "$suite_rev" || git -C "$suite_dir" fetch -q origin
  git -C "$suite_dir" checkout -q "$suite_rev"
fi


rm -rf "$out" && mkdir -p "$out"
# Task work dirs go under the results dir, not into the suite checkout.
export FLEUR_WORKDIR="$out/work"
cd "$suite_dir"
set +e
cwltest --test conformance_tests.yaml \
        --tool "$repo/bin/cwl-runner" \
        -j "$jobs" --timeout "$timeout" \
        --junit-xml "$out/junit.xml" --badgedir "$out/badges" \
        "$@" ${RUNNER_ARGS:+-- $RUNNER_ARGS} > "$out/cwltest.log" 2>&1
status=$?
set -e
tail -1 "$out/cwltest.log"

python3 - "$out" <<'PY'
# Pass/fail comes from cwltest's badge lists (badges/<tag>.md), not junit.xml:
# cwltest omits the <failure> element for failures with an empty message
# (e.g. timeouts), so junit.xml over-counts passes.
import collections, os, re, sys, xml.etree.ElementTree as ET
out = sys.argv[1]
bd = os.path.join(out, "badges")
def lists(tag):
    res, cur = {"passed": [], "failed": [], "unsupported": []}, None
    for line in open(os.path.join(bd, tag + ".md")):
        m = re.match(r"## List of (\w+) tests", line)
        if m: cur = m.group(1); continue
        m = re.match(r"- \[([^\]]+)\]", line)
        if m and cur in res: res[cur].append(m.group(1))
    return res
tags = sorted(f[:-3] for f in os.listdir(bd) if f.endswith(".md"))
table = {}
for t in tags:
    l = lists(t); n = sum(len(v) for v in l.values())
    table[t] = (len(l["passed"]), n)
passing = set(lists("all")["passed"])
open(os.path.join(out, "passing.txt"), "w").write("".join(p + "\n" for p in sorted(passing)))
errors = collections.Counter()
for tc in ET.parse(os.path.join(out, "junit.xml")).getroot().iter("testcase"):
    if tc.get("file") in passing: continue
    m = re.findall(r"cwl-runner error: (.*)", tc.findtext("system-err") or "")
    msg = m[-1] if m else "(no cwl-runner error; wrong output or timeout)"
    errors[re.sub(r"(/[^\s:'\"]+)+", "<path>", msg)[:140]] += 1
lines = [f"{t:<36} {p:>4}/{n:<4} {100*p//n:>3}%" for t, (p, n) in sorted(table.items(), key=lambda kv: (kv[0] != "all", kv[0]))]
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
