#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "Multi-sample variant calling — per-sample alignment, joint calling"
doc: |
  Short-read variant calling over a cohort, the way most real pipelines are
  shaped: index the reference once, align each sample in parallel, then call
  variants jointly so every sample gets a genotype at every site.

    reference ─┬─ bwa index ──┐
               │              ├─ align-sample (scatter: one sub-workflow per sample) ─ bams[] ─┐
    samples[] ─┼──────────────┘     bwa mem (-R @RG) → samtools sort → samtools index         │
               └─ samtools faidx ────────────────────────────────────────────────────────────┴─ bcftools mpileup (joint) ─ bcftools call ─ cohort.vcf ─ variant-matrix

  `samples` is an array of `{id, r1, r2?}` records (paired- and single-end
  samples can be mixed). Fill it from a samplesheet (`--samples sheet.csv`),
  by discovering FASTQ pairs (`--samples 'fastq/*_R{1,2}.fastq.gz'`), or in a
  job file. With `truth`, the matrix step also scores the calls.

  Exercises: a sub-workflow scattered over records, step `valueFrom` on record
  fields, a File[] with secondaryFiles into one joint step, optional
  inputs/outputs, and tool reuse across workflows (`../variant-calling/`).

$namespaces:
  fleur: https://github.com/fleur-cwl/fleur#

requirements:
  ScatterFeatureRequirement: {}
  SubworkflowFeatureRequirement: {}
  StepInputExpressionRequirement: {}

inputs:
  reference:
    type: File
    label: "Reference genome (FASTA)"
  samples:
    label: "Samples to call"
    type:
      type: array
      items:
        type: record
        name: Sample
        fields:
          id:
            type: string
            doc: "Sample id; becomes the sample's column in the VCF"
          r1:
            type: File
            doc: "Mate-1 (or single-end) FASTQ"
          r2:
            type: File?
            doc: "Mate-2 FASTQ; empty for single-end samples"
  cohort_name:
    type: string
    default: cohort
    label: "Name of the joint VCF (<cohort_name>.vcf)"
  min_qual:
    type: float
    default: 20.0
    label: "Minimum site QUAL for the variant matrix"
  truth:
    type: File?
    label: "Known variants (TSV) to score the calls against"

outputs:
  vcf:
    type: File
    label: "Joint-called variants (VCF)"
    outputSource: call/variants
  bams:
    type: File[]
    label: "Per-sample sorted, indexed BAMs"
    outputSource: align/bam
  matrix:
    type: File
    label: "Site x sample genotype matrix (TSV)"
    outputSource: summarize/matrix
  concordance:
    type: File?
    label: "Per-sample concordance with the truth set (only with truth)"
    outputSource: summarize/concordance

steps:
  bwa_index:
    run: ../variant-calling/bwa-index.cwl
    in:
      reference: reference
    out: [indexed_reference]

  faidx:
    run: ../variant-calling/samtools-faidx.cwl
    in:
      reference: reference
    out: [indexed_reference]

  align:
    run: align-sample.cwl
    scatter: sample
    # Fleur extension: every task of the sample's sub-workflow (bwa, sort,
    # index) is tagged with the sample id
    fleur:tag: $(inputs.sample.id)
    in:
      sample: samples
      reference: bwa_index/indexed_reference
    out: [bam]

  mpileup:
    run: bcftools-mpileup-joint.cwl
    in:
      reference: faidx/indexed_reference
      alignments: align/bam
      cohort_name: cohort_name
    out: [pileup]

  call:
    run: ../variant-calling/bcftools-call.cwl
    in:
      pileup: mpileup/pileup
    out: [variants]

  summarize:
    run: variant-matrix.cwl
    in:
      vcf: call/variants
      truth: truth
      min_qual: min_qual
    out: [matrix, concordance]
