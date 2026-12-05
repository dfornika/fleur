# Read QC: per-sample FASTQ statistics and a pass/fail report

```
samples (record[]) ── fastq-stats (scatter: one task per sample) ── stats[] ── qc-report ── qc_report.tsv
                                                                                        └─ passed_samples
```

A small nf-core-shaped pipeline: the main input is an array of sample records
`{id, r1, r2?}`, which is scattered so each sample gets its own task, then
gathered into one report. Every tool runs with the host's `python3` (standard
library only, scripts shipped through InitialWorkDirRequirement), so it needs
no containers. It runs in seconds and is part of the benchmark corpus
(`benchmark/manifest.edn`, case `:read-qc`).

## What it exercises

- **an array of records** as the main input, scattered over; record fields
  bound to the command line by their own `inputBinding`s;
- **an optional record field** (`r2`): sampleD is single-end and its record has
  no `r2` key, which reads as null (cwltool semantics);
- **`cwl.output.json`**: `qc-report` returns a File *and* a `string[]` of
  passing sample ids;
- **inputs of every scalar kind** (float, int, enum, optional string), as a
  target for command-line flags.

## Running

From the repo root, with the synthetic dataset in `../test-data/short-reads`:

```bash
cwl-runner --outdir out workflows/read-qc/read-qc.cwl workflows/read-qc/read-qc-job.yml
```

```
# Synthetic short reads
id       layout  reads  bases   mean_quality  pct_q30  pct_gc  status  reasons
sampleA  paired  3000   300000  36.49         99.97    50.09   PASS    -
sampleB  paired  3000   300000  36.49         99.98    50.11   PASS    -
sampleC  paired  3000   300000  24.27         34.84    49.9    FAIL    meanQ<30.0
sampleD  single  3000   300000  36.49         99.97    50.1    PASS    -
```

Without a job file, fill `samples` from the samplesheet or by discovering
FASTQ pairs (see the repo's docs on running without a job file):

```bash
cwl-runner workflows/read-qc/read-qc.cwl \
  --samples workflows/test-data/short-reads/samplesheet.csv --min_mean_quality 20

cwl-runner workflows/read-qc/read-qc.cwl \
  --samples 'workflows/test-data/short-reads/fastq/*_R{1,2}.fastq.gz' --report_format json
```
