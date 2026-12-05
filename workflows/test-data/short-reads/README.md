# Synthetic short-read dataset

A tiny (~1 MB), deterministic dataset with **known variants**, shared by the
`read-qc`, `variant-calling` and `multi-sample-variant-calling` examples and
by Fleur's tests. Regenerate it (byte-for-byte identical) with:

```bash
python3 generate_data.py
```

| file | contents |
|------|----------|
| `reference.fasta` | one 10 kb contig, `chr1` |
| `fastq/<id>_R1.fastq.gz`, `_R2` | 100 bp reads, ~30x, 300 bp fragments |
| `truth.tsv` | the SNPs planted in each sample (`sample chrom pos ref alt kind`) |
| `samplesheet.csv` | `id,r1,r2`: paths relative to this directory |
| `samplesheet-full.csv` | the same plus `group` and `paired` metadata columns |

| sample | layout | quality | SNPs |
|--------|--------|---------|------|
| sampleA | paired | good (mean Q ~36) | 2 shared + 3 private |
| sampleB | paired | good | 2 shared + 2 private |
| sampleC | paired | decays along the read (mean Q ~24, **fails read QC**) | 2 shared + 2 private |
| sampleD | **single-end** (no `_R2`) | good | 2 shared + 1 private |

The two shared positions (1500, 7200) carry different ALT alleles in different
samples, so the joint VCF has multi-allelic sites there. Every SNP is
homozygous, so bcftools calls it `1/1` (or `2/2`, ...).

The layout is meant for trying Fleur's job-file-free inputs:
- a samplesheet: `--samples samplesheet.csv`;
- file-pair discovery: `--samples 'fastq/*_R{1,2}.fastq.gz'`, where sampleD
  shows a sample with only one mate.
