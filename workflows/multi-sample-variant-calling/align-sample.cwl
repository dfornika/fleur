#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: Workflow
label: "Align one sample — bwa mem + samtools sort + samtools index"
doc: |
  Sub-workflow run once per sample by multi-sample-variant-calling.cwl.
  Takes a sample record `{id, r1, r2?}` and the already-indexed reference,
  and produces a coordinate-sorted, indexed BAM. The sample id becomes the
  read group (`@RG ID/SM`), so it is the sample's column name in the joint VCF.

requirements:
  StepInputExpressionRequirement: {}

inputs:
  sample:
    type:
      type: record
      name: Sample
      fields:
        id: string
        r1: File
        r2: File?
  reference:
    type: File
    secondaryFiles: [.amb, .ann, .bwt, .pac, .sa]

outputs:
  bam:
    type: File
    secondaryFiles: [.bai]
    outputSource: index_bam/indexed_bam

steps:
  align:
    run: ../variant-calling/bwa-mem.cwl
    in:
      reference: reference
      reads1: {source: sample, valueFrom: $(self.r1)}
      reads2: {source: sample, valueFrom: $(self.r2)}
      read_group:
        source: sample
        valueFrom: '@RG\tID:$(self.id)\tSM:$(self.id)'
    out: [sam]

  sort:
    run: ../variant-calling/samtools-sort.cwl
    in:
      alignments: align/sam
    out: [sorted_bam]

  index_bam:
    run: ../variant-calling/samtools-index.cwl
    in:
      bam: sort/sorted_bam
    out: [indexed_bam]
