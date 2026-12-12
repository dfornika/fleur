#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "One sample: qc → align → call"
doc: "The per-sample part of demo.cwl: three `work` steps in a chain."

requirements:
  InlineJavascriptRequirement: {}
  MultipleInputFeatureRequirement: {}
  StepInputExpressionRequirement: {}

inputs:
  sample: string
  seed: string
  min_secs: int
  max_secs: int
  fail_step: {type: string, doc: "The step this sample fails at, or empty"}
  flaky_rate: float

outputs:
  call: {type: File, outputSource: call/out}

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
  align:
    run: work.cwl
    in:
      sample: sample
      step: {default: align}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      fail: {source: fail_step, valueFrom: "$(self == 'align')"}
      flaky_rate: flaky_rate
      upstream: {source: [qc/out], linkMerge: merge_flattened}
    out: [out]
  call:
    run: work.cwl
    in:
      sample: sample
      step: {default: call}
      seed: seed
      min_secs: min_secs
      max_secs: max_secs
      fail: {source: fail_step, valueFrom: "$(self == 'call')"}
      flaky_rate: flaky_rate
      upstream: {source: [align/out], linkMerge: merge_flattened}
    out: [out]
