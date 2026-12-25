# Coming from Nextflow

Much of Fleur will feel familiar: a work directory of hashed task folders,
`--resume`, config profiles, retries with more memory. The main difference is
the language. A Nextflow pipeline is a program; a CWL workflow is a
description, in YAML, that several runners can execute.

| Nextflow | Fleur |
|---|---|
| `process` | a `CommandLineTool`, in its own file |
| `workflow` | a `Workflow`, whose steps name the outputs they use |
| a channel with many items | an array input, with `scatter` on the step |
| `collect()` | passing a scattered step's output to a step that takes an array |
| `Channel.fromFilePairs(...)` | `--samples 'fastq/*_R{1,2}.fastq.gz'` ([inputs](inputs.md#discovering-files)) |
| a samplesheet parsed with `splitCsv` | `--samples samplesheet.csv` ([inputs](inputs.md#samplesheets)) |
| `params.x`, `--x value` | a workflow input `x`, `--x value` |
| `when:` | `when:` on a step |
| `tag` | [`fleur:tag`](tags.md) |
| `publishDir` | `--outdir`, for the workflow's outputs |
| `nextflow.config`, `-c`, `-profile` | [`fleur.yml`](config.md), `-c`, `-p` |
| `withName: 'ALIGN.*' { memory = 32.GB }` | `steps: {"align*": {mem: 32G}}` |
| `errorStrategy 'retry'` with `task.attempt` | [`retry`](config.md#retry-retries-and-resource-escalation) in the config |
| `-resume` | [`--resume`](resume.md) |
| `-with-report`, `-with-timeline` | [`fleur report`](report.md) |
| `-with-trace` | `--trace FILE`, or [`fleur trace`](report.md#a-table-of-the-tasks) afterwards |
| `nextflow log` | `fleur runs`, or the [run picker](tui.md#looking-at-other-runs) |
| `work/ab/cdef…/.command.sh` | the same: [work directory](workdir.md) |

## What works differently

**Outputs are declared, not published.** A workflow lists its outputs, and
`--outdir` collects those. To keep an intermediate file, add it to the
workflow's `outputs`.

**Scattered steps wait for each other.** When one scattered step feeds
another, the second starts once *all* of the first has finished. To let each
sample run ahead on its own, as items in a channel do, put the per-sample
steps in a sub-workflow and scatter that. The
[multi-sample example](examples.md#multi-sample-variant-calling) does this.

**Tools don't see your directory.** A tool gets only the inputs it declares.
Scripts that a Nextflow pipeline would keep in `bin/` are passed in as inputs
or written with `InitialWorkDirRequirement`.

**A failure stops the run.** Fleur stops at the first task that fails for good,
after any retries. Finished tasks are kept for `--resume`.
