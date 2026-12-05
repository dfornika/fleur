# Multi-sample variant calling: per-sample alignment, joint calling

```
reference ─┬─ bwa index ──┐
           │              ├─ align-sample (scatter: one sub-workflow per sample) ─ bams[] ─┐
samples[] ─┼──────────────┘    bwa mem -R @RG → samtools sort → samtools index             │
           └─ samtools faidx ──────────────────────────────────────────────────────────────┴─ bcftools mpileup (joint) ─ bcftools call ─ cohort.vcf ─ variant-matrix
```

How most real cohort pipelines are shaped: index the reference **once**, align
each sample in parallel, then call variants **jointly** so every sample gets a
genotype at every site. It reuses the tools in `../variant-calling/`.

## What it exercises

- a **sub-workflow scattered over records** (`align-sample.cwl`), with step
  `valueFrom` pulling record fields (`$(self.r1)`, `$(self.r2)`) and building
  the read group from the sample id (`@RG\tID:<id>\tSM:<id>`);
- paired-end and single-end samples mixed in one array (an absent optional
  `r2` is null);
- a `File[]` with `secondaryFiles` (`.bai`) gathered into one joint step;
- optional inputs and outputs: with `truth`, `variant-matrix` also writes
  `concordance.tsv`.

## Files

| file | purpose |
|------|---------|
| `multi-sample-variant-calling.cwl` | the workflow |
| `align-sample.cwl` | per-sample sub-workflow: bwa mem → sort → index |
| `bcftools-mpileup-joint.cwl` | `bcftools mpileup` over all BAMs (`-a AD,DP`) |
| `variant-matrix.cwl` | site × sample genotype matrix, optional truth comparison (python) |
| `multi-sample-variant-calling-job.yml` | job over the synthetic dataset |

## Running

Containers come from StaPH-B (`staphb/bwa`, `staphb/samtools`,
`staphb/bcftools`), so you need Docker or Apptainer:

```bash
cwl-runner --container-engine apptainer --outdir out \
  workflows/multi-sample-variant-calling/multi-sample-variant-calling.cwl \
  workflows/multi-sample-variant-calling/multi-sample-variant-calling-job.yml
```

17 tasks; about 20 s once the images are pulled. On the synthetic data every
planted SNP is recovered (`concordance.tsv`):

```
sample   true_pos  false_pos  false_neg
sampleA  5         0          0
sampleB  4         0          0
sampleC  4         0          0
sampleD  3         0          0
```

Without a job file:

```bash
cd workflows/test-data/short-reads
cwl-runner --container-engine apptainer ../../multi-sample-variant-calling/multi-sample-variant-calling.cwl \
  --reference reference.fasta --truth truth.tsv --samples samplesheet.csv
```
