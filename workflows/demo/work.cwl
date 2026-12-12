#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: CommandLineTool
label: "work — a stand-in for a real tool: sleeps, logs progress, may fail"
doc: |
  Pretends to process one sample in one pipeline step (and, for a step
  scattered over parts such as genome regions, one `part`). It "works" for
  `weight` × a number of seconds between `min_secs` and `max_secs`, logging
  progress to stderr, then writes `<sample>.<step>[.<part>].txt`: the lines
  of its input files (`reads`, `ref`, `upstream`) plus one of its own, so
  the final files show each sample's lineage.

  The duration comes from a hash of (seed, sample, step, part), so a rerun behaves
  the same way and `--resume` reuses the same tasks. `fail` makes the task
  fail (exit 3) partway through; `flaky_rate` makes it fail at random with
  exit 75, so a retry (`retryOn: [75]`, see fleur.yml) usually succeeds.

  Runs on the host with `python3` (standard library only).

requirements:
  InlineJavascriptRequirement: {}
  InitialWorkDirRequirement:
    listing:
      - entryname: work.py
        entry: |
          import argparse, hashlib, random, sys, time

          p = argparse.ArgumentParser()
          p.add_argument("--sample", required=True)
          p.add_argument("--step", required=True)
          p.add_argument("--part", default="")
          p.add_argument("--weight", type=float, default=1.0)
          p.add_argument("--ref")
          p.add_argument("--seed", default="fleur")
          p.add_argument("--min-secs", type=float, default=5)
          p.add_argument("--max-secs", type=float, default=30)
          p.add_argument("--fail", action="store_true")
          p.add_argument("--flaky-rate", type=float, default=0)
          p.add_argument("upstream", nargs="*")
          a = p.parse_args()

          def unit(what):
              """A number in [0, 1) fixed by (seed, sample, step, what)."""
              key = "|".join([a.seed, a.sample, a.step, a.part, what]).encode()
              return int.from_bytes(hashlib.sha256(key).digest()[:8], "big") / 2.0 ** 64

          name = a.step + ("." + a.part if a.part else "")

          def log(msg):
              print("[%s %s] %s" % (name, a.sample, msg), file=sys.stderr, flush=True)

          secs = a.weight * (a.min_secs + unit("time") * max(0.0, a.max_secs - a.min_secs))
          doomed = a.fail
          flaky = random.random() < a.flaky_rate
          fail_at = secs * (0.2 + 0.6 * unit("when")) if (doomed or flaky) else None

          inputs = ([a.ref] if a.ref else []) + a.upstream
          lines = []
          for path in inputs:
              with open(path) as fh:
                  lines += fh.read().splitlines()
          log("starting: %.0fs of work on %d input file(s)" % (secs, len(inputs)))

          t0 = time.time()
          tick = max(1.0, secs / 10)
          while True:
              elapsed = time.time() - t0
              if fail_at is not None and elapsed >= fail_at:
                  if doomed:
                      log("error: simulated failure (fail_rate: fails again until fixed)")
                      sys.exit(3)
                  log("error: simulated transient failure (flaky_rate: exit 75, retry me)")
                  sys.exit(75)
              if elapsed >= secs:
                  break
              stop = fail_at if fail_at is not None else secs
              time.sleep(max(0.05, min(tick, stop - elapsed)))
              log("%3.0f%%" % min(100.0, 100.0 * (time.time() - t0) / secs))

          lines.append("%s %s %.1fs" % (name, a.sample, secs))
          with open("%s.%s.txt" % (a.sample, name), "w") as fh:
              fh.write("\n".join(lines) + "\n")
          print("%s %s: done in %.1fs" % (name, a.sample, secs))
          log("done")
  ResourceRequirement:
    coresMin: 1
    ramMin: 64

baseCommand: [python3, work.py]

inputs:
  sample: {type: string, inputBinding: {prefix: --sample}}
  step: {type: string, inputBinding: {prefix: --step}}
  part: {type: 'string?', inputBinding: {prefix: --part}, doc: "e.g. a region, for a scattered step"}
  weight: {type: float, default: 1.0, inputBinding: {prefix: --weight}, doc: "Scales the duration"}
  ref: {type: 'File?', inputBinding: {prefix: --ref}}
  reads: {type: 'File?', inputBinding: {position: 9}}
  seed: {type: string, inputBinding: {prefix: --seed}}
  min_secs: {type: int, inputBinding: {prefix: --min-secs}}
  max_secs: {type: int, inputBinding: {prefix: --max-secs}}
  fail: {type: boolean, default: false, inputBinding: {prefix: --fail}}
  flaky_rate: {type: float, inputBinding: {prefix: --flaky-rate}}
  upstream: {type: 'File[]?', inputBinding: {position: 10}}

outputs:
  out:
    type: File
    outputBinding:
      glob: '$(inputs.sample + "." + inputs.step + (inputs.part ? "." + inputs.part : "") + ".txt")'
