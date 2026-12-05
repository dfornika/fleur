#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: CommandLineTool
label: "bcftools mpileup (joint) — genotype likelihoods over several BAMs at once"

requirements:
  DockerRequirement:
    dockerPull: "staphb/bcftools:1.17"

baseCommand: [bcftools, mpileup]

arguments:
  - prefix: "-f"
    valueFrom: $(inputs.reference.path)
  - prefix: "-a"
    valueFrom: "FORMAT/AD,FORMAT/DP"
  - prefix: "-d"
    valueFrom: $(inputs.max_depth)
  - "-O"
  - "u"
  - prefix: "-o"
    valueFrom: $(inputs.cohort_name).bcf

inputs:
  reference:
    type: File
    label: "faidx-indexed reference genome"
    secondaryFiles: [.fai]
  alignments:
    type: File[]
    label: "Coordinate-sorted, indexed BAMs (one per sample)"
    secondaryFiles: [.bai]
    inputBinding:
      position: 1
  cohort_name:
    type: string
    default: cohort
  max_depth:
    type: int
    default: 250

outputs:
  pileup:
    type: File
    label: "Genotype likelihoods for all samples (BCF)"
    outputBinding:
      glob: $(inputs.cohort_name).bcf
