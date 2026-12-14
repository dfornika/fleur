# Variant calling with tools from bio-cwl-tools

Per-sample variant calling assembled entirely from community CWL tools in
[bio-cwl-tools](https://github.com/common-workflow-library/bio-cwl-tools).
The two workflow files here are just wiring: every step's `run:` is a URL to a
bio-cwl-tools file, which Fleur downloads at run time.

```
reference ─┬─ faidx      (samtools_faidx) ───────────────┐
           └─ bwa_index  (BWA-Mem2-index) ─┐             │
samples ── per_sample (scatter) ───────────┴─────────────┴─┐
             trim (fastp) → align (BWA-Mem2) → sort → index → stats
                                                       └─→ call (lofreq)
           multiqc (fastp + samtools stats of every sample)
```

## Running it

The tools run in containers (biocontainers images), so you need Docker or
Apptainer. From the repository root:

```bash
cwl-runner --container-engine apptainer -c workflows/remote-variant-calling/fleur.yml \
  --outdir results \
  workflows/remote-variant-calling/remote-variant-calling.cwl \
  --reference workflows/test-data/short-reads/reference.fasta \
  --samples workflows/remote-variant-calling/samplesheet.csv
```

`results/` then holds `<sample>.bam` (+ `.bai`), `<sample>_variant.vcf`,
`<sample>.fastp.html` and `multiqc.html`. On the synthetic data, lofreq
calls exactly the SNPs planted in sampleA and sampleB (`truth.tsv`). sampleC
is the low-quality sample: fastp drops all of its reads, so its VCF is empty
and multiqc shows why.

`fleur.yml` scales the tools' resource hints (10–20 GB each) down to 2 cpus
and 2 GB per task, plenty for the 10 kb test data.

## Remote tools

- **Pinned:** each URL names a bio-cwl-tools commit, so the tools can't change
  under you. A branch URL works too and is downloaded again on each run.
- **Cached:** copies are kept under `<workdir>/.fleur/remote/`. When a download
  fails and a copy from an earlier run exists, Fleur uses it with a warning,
  so `--resume` works offline.
- **Relative references** inside a downloaded tool (another `run:`, an
  `$import`) resolve against its URL.

## Notes on the tools

- **Single-end reads aren't supported** by fastp.cwl at this commit: its
  `out_fastq2` output reads `inputs.fastq2.nameroot`, which fails when
  `fastq2` is null. The demo therefore uses the three paired samples from the
  test data (`samplesheet.csv` here), not sampleD.
- **Formats:** the tools declare EDAM formats and use `$(inputs.x.format)`.
  The workflow declares the formats of its inputs, and Fleur fills them in for
  input files that have none (see `docs/inputs.md`).
- **samtools_sort.cwl** fails if `force_format` is null, so the workflow always
  passes `BAM`.
- **lofreq_call.cwl** stages `reads_index` into its work dir and finds the
  BAM there by name, so the indexed BAM (with its `.bai`) is passed as both
  `reads_align` and `reads_index`.
- **Renaming:** fastp always writes `fastp.json`/`fastp.html`, so each report
  is renamed after its sample (bio-cwl-tools' `util/rename.cwl`) before multiqc
  and publishing. The BAM is renamed the same way.
