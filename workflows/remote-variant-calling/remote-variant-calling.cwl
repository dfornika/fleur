#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: Per-sample variant calling built from bio-cwl-tools
doc: |
  Trim (fastp), align (bwa-mem2), sort/index/stats (samtools) and call
  variants (lofreq) for each sample, then summarize QC (multiqc). Every tool
  is a CWL file from https://github.com/common-workflow-library/bio-cwl-tools,
  referenced by URL at a pinned commit and downloaded by Fleur at run time.

$namespaces:
  edam: http://edamontology.org/
  fleur: https://github.com/fleur-cwl/fleur#

requirements:
  ScatterFeatureRequirement: {}
  SubworkflowFeatureRequirement: {}
  StepInputExpressionRequirement: {}
  InlineJavascriptRequirement: {}

inputs:
  reference:
    type: File
    format: edam:format_1929  # FASTA
  samples:
    type:
      type: array
      items:
        type: record
        name: Sample
        fields:
          id: string
          r1: {type: File, format: edam:format_1930}   # FASTQ
          r2: {type: File, format: edam:format_1930}
  min_cov:
    type: int
    default: 10

outputs:
  bams:
    type: File[]
    outputSource: per_sample/bam
  vcfs:
    type: File[]
    outputSource: per_sample/vcf
  fastp_reports:
    type: File[]
    outputSource: per_sample/fastp_html
  multiqc_report:
    type: File
    outputSource: multiqc/multiqc_html

steps:
  faidx:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/samtools/samtools_faidx.cwl
    in: {sequences: reference}
    out: [sequences_index]

  bwa_index:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/bwa/BWA-Mem2-index.cwl
    in: {sequences: reference}
    out: [indexed_sequences]

  per_sample:
    run: per-sample.cwl
    fleur:tag: $(inputs.sample.id)
    scatter: sample
    in:
      sample: samples
      bwa_reference: bwa_index/indexed_sequences
      fasta: reference
      fai: faidx/sequences_index
      min_cov: min_cov
    out: [bam, vcf, fastp_html, qc]

  multiqc:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/multiqc/multiqc.cwl
    in:
      qc_files_array_of_array: per_sample/qc
    out: [multiqc_html]
