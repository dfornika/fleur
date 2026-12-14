cwlVersion: v1.2
class: Workflow
label: Trim, align and call one sample (bio-cwl-tools)

requirements:
  StepInputExpressionRequirement: {}
  MultipleInputFeatureRequirement: {}
  InlineJavascriptRequirement: {}

inputs:
  sample:
    type:
      type: record
      fields:
        id: string
        r1: File
        r2: File
  bwa_reference:
    type: File
    secondaryFiles: [.bwt.2bit.64, .ann, .amb, .pac, ".0123"]
  fasta: File
  fai: File
  min_cov: int

outputs:
  bam:
    type: File
    outputSource: index_bam/bam_sorted_indexed
  vcf:
    type: File
    outputSource: call/vcf
  fastp_html:
    type: File
    outputSource: name_fastp_html/outfile
  qc:
    type: File[]
    outputSource: [name_fastp_json/outfile, stats/stats]
    linkMerge: merge_flattened

steps:
  trim:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/fastp/fastp.cwl
    in:
      fastq1: {source: sample, valueFrom: $(self.r1)}
      fastq2: {source: sample, valueFrom: $(self.r2)}
      threads: {default: 2}
    out: [out_fastq1, out_fastq2, html_report, json_report]

  # fastp always writes fastp.json/fastp.html: name them after the sample so
  # multiqc and the published outputs can tell them apart
  name_fastp_json:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/util/rename.cwl
    in:
      srcfile: trim/json_report
      newname: {source: sample, valueFrom: $(self.id).fastp.json}
    out: [outfile]

  name_fastp_html:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/util/rename.cwl
    in:
      srcfile: trim/html_report
      newname: {source: sample, valueFrom: $(self.id).fastp.html}
    out: [outfile]

  align:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/bwa/BWA-Mem2.cwl
    in:
      reference_genome: bwa_reference
      reads: trim/out_fastq1
      paired_reads_2: trim/out_fastq2
      read_group_header_line:
        source: sample
        valueFrom: '@RG\tID:$(self.id)\tSM:$(self.id)'
    out: [aligned_reads]

  sort:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/samtools/samtools_sort.cwl
    in:
      unsorted_alignments: align/aligned_reads
      force_format: {default: BAM}
    out: [sorted_alignments]

  name_bam:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/util/rename.cwl
    in:
      srcfile: sort/sorted_alignments
      newname: {source: sample, valueFrom: $(self.id).bam}
    out: [outfile]

  index_bam:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/samtools/samtools_index.cwl
    in: {bam_sorted: name_bam/outfile}
    out: [bam_sorted_indexed]

  stats:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/samtools/samtools_stats.cwl
    in: {input_file: index_bam/bam_sorted_indexed}
    out: [stats]

  call:
    run: https://raw.githubusercontent.com/common-workflow-library/bio-cwl-tools/810495363e06f80529633389ec25f8bb6b961844/lofreq/lofreq_call.cwl
    in:
      reference_fasta: fasta
      reference_index: fai
      # lofreq_call stages reads_index into its work dir and names the BAM
      # there by basename: pass the indexed BAM (with its .bai) as both
      reads_align: index_bam/bam_sorted_indexed
      reads_index: index_bam/bam_sorted_indexed
      min_cov: min_cov
    out: [vcf]
