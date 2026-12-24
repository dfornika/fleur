#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "One sample: qc → [trim] → align → call (per region) → merge; metrics"
doc: |
  The per-sample part of demo.cwl:

    qc ── trim? ── align ──┬── call (scatter over regions) ── merge
                    ref ──┘└── metrics

  `trim` runs only for the samples that need it (`when`); `align` takes the
  trimmed reads if there are any, else the QC'd ones (`pickValue:
  first_non_null`). `call` is scattered over the regions, and each of its
  tasks is tagged "<sample> <region>". `metrics` runs beside `call`.

$namespaces:
  fleur: https://github.com/fleur-cwl/fleur#

requirements:
  InlineJavascriptRequirement: {}
  MultipleInputFeatureRequirement: {}
  StepInputExpressionRequirement: {}
  ScatterFeatureRequirement: {}

inputs:
  sample: string
  seed: string
  min_secs: int
  max_secs: int
  fail_step: {type: string, doc: "The step this sample fails at, or empty"}
  flaky_rate: float
  trim: {type: boolean, doc: "Whether this sample's reads need trimming"}
  ref: File
  regions: string[]

outputs:
  calls: {type: File, outputSource: merge/out}
  metrics: {type: File, outputSource: metrics/out}

steps:
  qc:
    run: work.cwl
    in:
      sample: sample
      step: {default: qc}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      fail: {source: fail_step, valueFrom: "$(self == 'qc')"}
      flaky_rate: flaky_rate
    out: [out]

  trim:
    run: work.cwl
    when: $(inputs.trim)
    in:
      trim: trim
      sample: sample
      step: {default: trim}
      weight: {default: 0.6}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: flaky_rate
      reads: qc/out
    out: [out]

  align:
    run: work.cwl
    in:
      sample: sample
      step: {default: align}
      weight: {default: 1.5}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      fail: {source: fail_step, valueFrom: "$(self == 'align')"}
      flaky_rate: flaky_rate
      ref: ref
      reads:
        source: [trim/out, qc/out]
        pickValue: first_non_null
    out: [out]

  call:
    run: work.cwl
    scatter: part
    # sample and region: `api/task` finds "sample007 chr2"
    fleur:tag: $(inputs.sample + " " + inputs.part)
    in:
      sample: sample
      step: {default: call}
      part: regions
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      fail: {source: fail_step, valueFrom: "$(self == 'call')"}
      flaky_rate: flaky_rate
      reads: align/out
    out: [out]

  merge:
    run: work.cwl
    in:
      sample: sample
      step: {default: merge}
      weight: {default: 0.2}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      flaky_rate: flaky_rate
      upstream: call/out
    out: [out]

  metrics:
    run: work.cwl
    in:
      sample: sample
      step: {default: metrics}
      weight: {default: 0.5}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      fail: {source: fail_step, valueFrom: "$(self == 'metrics')"}
      flaky_rate: flaky_rate
      reads: align/out
    out: [out]
