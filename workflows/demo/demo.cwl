#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "Demo — many samples, slow fake tools, optional failures"
doc: |
  A pipeline-shaped workflow that does no real work, for watching runs (the
  TUI, `--progress`), trying the REPL fix-and-rerun loop, and smoke-testing
  executors. Runs anywhere with `python3`; no containers or data.

    n ── samples ── per_sample (scatter, tagged by sample id) ── joint
                      qc → align → call   (a sub-workflow)

  Every task sleeps a deterministic, per-sample time in [min_secs,
  max_secs]. `fail_rate` makes a fraction of the samples fail at one of
  their steps (the same samples and steps every time, for a given seed).
  Only that task's command line carries the failure, so "fixing" it
  (`--fail-rate 0`) with `--resume` reruns just the broken samples, from the
  failed step on. `flaky_rate` makes tasks fail at random with exit 75,
  which `fleur.yml` retries.

$namespaces:
  fleur: https://github.com/dfornika/fleur#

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

outputs:
  calls: {type: 'File[]', outputSource: per_sample/call}
  cohort: {type: File, outputSource: joint/out}

steps:
  samples:
    run:
      class: ExpressionTool
      doc: |
        Sample ids sample001..sampleNNN and, for each, the step it fails at
        ("" for none): a `fail_rate` fraction of the samples, picked by a
        hash of (seed, id).
      inputs: {n: int, fail_rate: float, seed: string}
      outputs: {ids: 'string[]', fail_steps: 'string[]'}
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
          var steps = ["qc", "align", "call"];
          var ids = [], fails = [];
          for (var i = 1; i <= inputs.n; i++) {
            var s = "000" + i;
            var id = "sample" + s.substr(s.length - 3);
            ids.push(id);
            var doomed = unit(inputs.seed + "|" + id) < inputs.fail_rate;
            fails.push(doomed ? steps[Math.floor(unit(id + "|" + inputs.seed) * 3)] : "");
          }
          return {ids: ids, fail_steps: fails};
        }
    in: {n: n, fail_rate: fail_rate, seed: seed}
    out: [ids, fail_steps]

  per_sample:
    run: sample.cwl
    scatter: [sample, fail_step]
    scatterMethod: dotproduct
    # every task of the sample's sub-workflow is tagged with its id
    fleur:tag: $(inputs.sample)
    in:
      sample: samples/ids
      fail_step: samples/fail_steps
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: flaky_rate
    out: [call]

  joint:
    run: work.cwl
    in:
      sample: {default: cohort}
      step: {default: joint}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: {default: 0.0}
      upstream: per_sample/call
    out: [out]
