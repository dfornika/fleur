# Running without a job file

A CWL runner needs an *input object*. Fleur can build it from a job file
(YAML/JSON), from **flags named after the document's inputs**, from a
**samplesheet**, or by **discovering files**, in any combination. Each of
these only builds the input object, so type checks, caching and `--resume`
work exactly as with a job file.

The examples use `workflows/read-qc/` and the synthetic dataset in
`workflows/test-data/short-reads/`:

```bash
cd workflows/test-data/short-reads
```

## Input flags

```
cwl-runner [options] <document.cwl> [<job.yml>] [--<input> value ...]
```

Every input of the document is a flag. To list them with their types,
defaults and docs:

```bash
cwl-runner ../../read-qc/read-qc.cwl --help
```

```
  --samples SHEET|PATTERN           (record{id: string, r1: File, r2: File?})[]  (required)
        Samples to check
        a samplesheet (.csv/.tsv/.json/.yml) with columns id,r1,r2
        or a file pattern, e.g. 'fastq/*_R{1,2}.fastq.gz'
  --min_mean_quality NUM            float  (default: 30.0)
  --report_format tsv|json          enum{tsv|json}  (default: tsv)
  ...
```

Values are parsed by declared type:

| type | flag |
|------|------|
| `File`, `Directory` | a path, relative to the current directory (or a URL) |
| `int`, `long`, `float`, `double` | a number; a bad value is an error naming the flag |
| `boolean` | `--x` (true), `--no-x` (false), or `--x=false` |
| `enum` | one of the symbols (with a did-you-mean on typos) |
| `string` | as given |
| arrays of the above | several values (`--reads a.fq b.fq`), repeated flags, or a quoted glob (`--reads 'data/*.fq.gz'`, sorted) |
| a record, an array of records | a samplesheet, or a file pattern (below) |
| anything else | a YAML/JSON literal: `--matrix '[[1, 2], [3]]'` |

- `-` and `_` are interchangeable: `--min-mean-quality` = `--min_mean_quality`.
- `--name=value` works as well as `--name value`.
- Flags override values from a job file given before them:
  `cwl-runner wf.cwl job.yml --threads 16`.
- Fleur's own options normally go before the document, but are accepted
  after it too (`... --samples s.csv -q --outdir out`) unless an input has
  the same name.
- Every problem is reported at once (unknown flags with a did-you-mean,
  missing files, bad numbers, missing required inputs), before anything runs.
- **File formats:** a File with no `format` gets the one format its input
  (or record field) declares, e.g. `format: edam:format_1929`, however the
  input object was built (flags, samplesheet or job file). Tools such as
  bio-cwl-tools use `$(inputs.x.format)` for their outputs, so declaring the
  format on the workflow input is enough. An input that lists several formats
  leaves the File without one.

## Samplesheets

An input that is an array of records (nf-core style samples) takes a
samplesheet:

```bash
cwl-runner ../../read-qc/read-qc.cwl --samples samplesheet.csv
```

```csv
id,r1,r2
sampleA,fastq/sampleA_R1.fastq.gz,fastq/sampleA_R2.fastq.gz
sampleD,fastq/sampleD_R1.fastq.gz,
```

- **Formats**: `.csv`, `.tsv` (also `.tab`, `.txt`), `.json` (a list of
  objects), `.jsonl`/`.ndjson` (one object per line), `.yml`/`.yaml`.
- **Columns** match record fields by name (also ignoring case, `-`, `_` and
  spaces: `Sample-ID` fills `sample_id`). A missing column for a required
  field is an error; extra columns (metadata) are ignored with a warning.
- **Cells** are converted by field type. File/Directory paths are relative to
  the samplesheet's directory (then the current directory), so a sheet works
  from anywhere. An empty cell is null for an optional field (here: a
  single-end sample with no `r2`). An array field takes `a;b;c`. In JSON/YAML
  sheets values keep their types, and File objects
  (`{class: File, path: ...}`) are accepted.
- **Errors** name the line, the sample and the column, all at once:

  ```
  bad.csv line 2 (a), column r2: file not found: missing_R2.fq.gz (looked in /data and /home/me)
  bad.csv line 3 (b), column r1: a value is required (File)
  ```

  Duplicate sample ids are rejected.

A single `record` input takes a sheet with exactly one row (or a YAML/JSON
object literal).

`--make-samplesheet INPUT` prints the header to start from:

```bash
cwl-runner --make-samplesheet samples ../../read-qc/read-qc.cwl   # id,r1,r2
```

### Parallel arrays

Workflows written with parallel arrays instead of records (`ids: string[]`,
`r1s: File[]`, scattered with `dotproduct`) can still be filled from one
sheet, column by column:

```bash
cwl-runner --sheet samplesheet.csv --map id=ids,r1=r1s,r2=r2s wf.cwl
```

Without `--map`, columns fill the array inputs with the same name.

## Discovering files

Like Nextflow's `fromFilePairs`, a quoted file pattern builds one record per
sample:

```bash
cwl-runner ../../read-qc/read-qc.cwl --samples 'fastq/*_R{1,2}.fastq.gz'
```

- The files are grouped by what the wildcards (`*`, `?`, `[...]`, `**`)
  matched: `sampleA`. With several wildcards the parts are joined with `_`.
- The `{1,2}` alternatives fill the record's File fields in order:
  `_R1` → `r1`, `_R2` → `r2`. The group key fills the record's first string
  field, preferring one named `id`, `sample`, `sample_id` or `name`.
- A sample without a match for an optional field gets null (sampleD is
  single-end). A missing required file, two files for one field, or a
  required field that file names cannot fill (use a samplesheet) is an error.
- Records are sorted by key. A pattern without `{}` fills the first File
  field only.

**Quote the pattern.** Unquoted, the shell expands it into a list of files.
Fleur notices and says so.

## Templates and reproducing a run

`--make-template` prints a job file for the document (like
`cwltool --make-template`): every input with its default, a typed
placeholder when required, or `null` when optional, with types and docs as
comments.

```bash
cwl-runner ../../read-qc/read-qc.cwl --make-template > job.yml
```

Every run records the input object it started with in the work directory, with
absolute paths, as a valid job file:

```
work/.fleur/runs/<run-id>/inputs.json
```

So a run started from flags or a samplesheet can be repeated exactly:

```bash
cwl-runner ../../read-qc/read-qc.cwl work/.fleur/runs/<run-id>/inputs.json
```

## Example: a cohort from a samplesheet

```bash
cd workflows/test-data/short-reads
cwl-runner --container-engine apptainer --outdir out \
  ../../multi-sample-variant-calling/multi-sample-variant-calling.cwl \
  --reference reference.fasta --truth truth.tsv --samples samplesheet.csv
```

This indexes the reference once, aligns the four samples in parallel, calls
them jointly and scores the calls against `truth.tsv`.
