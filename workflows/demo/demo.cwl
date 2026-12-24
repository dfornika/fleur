#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "Demo — many samples, slow fake tools, optional failures"
doc: |
  A pipeline-shaped workflow that does no real work, for watching runs (the
  TUI, `--progress`), trying the REPL fix-and-rerun loop, and smoke-testing
  executors. Runs anywhere with `python3`; no containers or data.

    samples ──┬── per_sample (scatter over samples, tagged by sample id) ── joint ── annotate?
    reference ┘     qc → trim? → align → call (scatter over regions) → merge      └─ report?
                                       └→ metrics ─────────────────────────────────┘

  Every task sleeps a deterministic, per-sample time in [min_secs,
  max_secs] (scaled per step). `trim_rate` of the samples go through `trim`
  (a `when` step); the rest skip it. `report` runs unless `--no-report`;
  `annotate` only with `--annotate`, so by default it shows as skipped.

  `fail_rate` makes a fraction of the samples fail at one of their steps
  (the same samples and steps every time, for a given seed). Only that
  task's command line carries the failure, so "fixing" it (`--fail-rate 0`)
  with `--resume` reruns just the broken samples, from the failed step on.
  `flaky_rate` makes tasks fail at random with exit 75, which `fleur.yml`
  retries.

$namespaces:
  fleur: https://github.com/fleur-cwl/fleur#

requirements:
  InlineJavascriptRequirement: {}
  ScatterFeatureRequirement: {}
  SubworkflowFeatureRequirement: {}

inputs:
  n: {type: int, default: 24, doc: "Number of samples"}
  min_secs: {type: int, default: 5, doc: "Shortest task, in seconds"}
  max_secs: {type: int, default: 30, doc: "Longest task, in seconds"}
  fail_rate: {type: float, default: 0.0, doc: "Fraction of samples that fail at one of their steps (exit 3)"}
  flaky_rate: {type: float, default: 0.0, doc: "Chance a task fails at random (exit 75, retryable)"}
  seed: {type: string, default: fleur, doc: "Changes which tasks are slow or fail"}
  regions: {type: int, default: 3, doc: "Number of regions each sample's calling is scattered over"}
  trim_rate: {type: float, default: 0.5, doc: "Fraction of samples whose reads get trimmed"}
  report: {type: boolean, default: true, doc: "Run the report step"}
  annotate: {type: boolean, default: false, doc: "Run the annotate step"}

outputs:
  calls: {type: 'File[]', outputSource: per_sample/calls}
  cohort: {type: File, outputSource: joint/out}
  annotated: {type: 'File?', outputSource: annotate/out}
  report: {type: 'File?', outputSource: report/out}

steps:
  samples:
    run:
      class: ExpressionTool
      doc: |
        Sample ids sample001..sampleNNN and, for each, the step it fails at
        ("" for none; a `fail_rate` fraction of the samples) and whether its
        reads get trimmed (a `trim_rate` fraction), picked by hashes of
        (seed, id); and the region names chr1..chrN.
      inputs: {n: int, fail_rate: float, trim_rate: float, seed: string, regions: int}
      outputs: {ids: 'string[]', fail_steps: 'string[]', trims: 'boolean[]', regions: 'string[]'}
      expression: |
        ${
          // a number in [0, 1): string hash, then Park–Miller rounds to mix
          // (all products stay below 2^53, so plain JS numbers are exact)
          var M = 2147483647;
          function unit(s) {
            var h = 7;
            for (var i = 0; i < s.length; i++) { h = (h * 31 + s.charCodeAt(i)) % M; }
            for (var r = 0; r < 4; r++) { h = (h * 48271) % M; }
            return h / M;
          }
          var steps = ["qc", "align", "call", "metrics"];
          var ids = [], fails = [], trims = [], regions = [];
          for (var i = 1; i <= inputs.n; i++) {
            var s = "000" + i;
            var id = "sample" + s.substr(s.length - 3);
            ids.push(id);
            var doomed = unit(inputs.seed + "|" + id) < inputs.fail_rate;
            fails.push(doomed ? steps[Math.floor(unit(id + "|" + inputs.seed) * steps.length)] : "");
            trims.push(unit("trim|" + inputs.seed + "|" + id) < inputs.trim_rate);
          }
          for (var r = 1; r <= inputs.regions; r++) { regions.push("chr" + r); }
          return {ids: ids, fail_steps: fails, trims: trims, regions: regions};
        }
    in: {n: n, fail_rate: fail_rate, trim_rate: trim_rate, seed: seed, regions: regions}
    out: [ids, fail_steps, trims, regions]

  reference:
    run: work.cwl
    in:
      sample: {default: reference}
      step: {default: index}
      weight: {default: 0.5}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: {default: 0.0}
    out: [out]

  per_sample:
    run: sample.cwl
    scatter: [sample, fail_step, trim]
    scatterMethod: dotproduct
    # every task of the sample's sub-workflow is tagged with its id
    fleur:tag: $(inputs.sample)
    in:
      sample: samples/ids
      fail_step: samples/fail_steps
      trim: samples/trims
      ref: reference/out
      regions: samples/regions
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: flaky_rate
    out: [calls, metrics]

  joint:
    run: work.cwl
    in:
      sample: {default: cohort}
      step: {default: joint}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: {default: 0.0}
      upstream: per_sample/calls
    out: [out]

  annotate:
    run: work.cwl
    when: $(inputs.annotate)
    in:
      annotate: annotate
      sample: {default: cohort}
      step: {default: annotate}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: {default: 0.0}
      reads: joint/out
    out: [out]

  report:
    run: work.cwl
    when: $(inputs.report)
    in:
      report: report
      sample: {default: cohort}
      step: {default: report}
      weight: {default: 0.3}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: {default: 0.0}
      reads: joint/out
      upstream: per_sample/metrics
    out: [out]
