#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "Read QC — per-sample FASTQ statistics and a pass/fail report"
doc: |
  Computes read statistics for a set of samples and reports which pass QC.

    samples (record[]) ── fastq-stats (scatter: one task per sample) ── stats[] ── qc-report ── report
                                                                                            └─ passed_samples

  Every tool runs on the host with `python3` (no containers), so this
  workflow runs anywhere. It is shaped like an nf-core-style pipeline: the
  main input is an array of sample records `{id, r1, r2?}`, which Fleur can
  fill from a samplesheet (`--samples samplesheet.csv`) or by discovering
  FASTQ pairs (`--samples 'fastq/*_R{1,2}.fastq.gz'`). Its other inputs cover
  every scalar kind (float, int, enum, optional string) for command-line
  flags.

$namespaces:
  fleur: https://github.com/fleur-cwl/fleur#

requirements:
  ScatterFeatureRequirement: {}

inputs:
  samples:
    label: "Samples to check"
    doc: "One record per sample: id, mate-1 FASTQ and (paired-end only) mate-2 FASTQ."
    type:
      type: array
      items:
        type: record
        name: Sample
        fields:
          id:
            type: string
            doc: "Sample id (used to name outputs)"
          r1:
            type: File
            doc: "Mate-1 (or single-end) FASTQ, optionally gzipped"
          r2:
            type: File?
            doc: "Mate-2 FASTQ; empty for single-end samples"
  min_mean_quality:
    type: float
    default: 30.0
    label: "Minimum mean base quality (Phred) for a sample to pass"
  min_reads:
    type: int
    default: 1000
    label: "Minimum number of reads for a sample to pass"
  report_format:
    type:
      type: enum
      symbols: [tsv, json]
    default: tsv
    label: "Report format"
  title:
    type: string?
    label: "Title written at the top of the report"

outputs:
  report:
    type: File
    outputSource: report/report
  sample_stats:
    type: File[]
    outputSource: stats/stats
  passed_samples:
    type: string[]
    outputSource: report/passed_samples

steps:
  stats:
    run: fastq-stats.cwl
    label: "Read statistics, one task per sample"
    scatter: sample
    # Fleur extension (ignored by other runners): name each task after its
    # sample in logs, the TUI and `api/task` lookups ("stats/2 (sampleC)")
    fleur:tag: $(inputs.sample.id)
    in:
      sample: samples
    out: [stats]

  report:
    run: qc-report.cwl
    label: "Collate statistics and apply thresholds"
    in:
      stats: stats/stats
      min_mean_quality: min_mean_quality
      min_reads: min_reads
      report_format: report_format
      title: title
    out: [report, passed_samples]
