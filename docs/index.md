---
title: Fleur
description: A Common Workflow Language runner for laptops and SLURM clusters
hide: [navigation, toc]
---

<div class="hero" markdown>

# Run CWL workflows, and see what they're doing

Fleur runs [Common Workflow Language](https://www.commonwl.org/) pipelines on
your laptop or a SLURM cluster. It runs independent steps in parallel, shows
you every task as it happens, and picks up where it left off when something
breaks.

[Get started](install.md){ .md-button .md-button--primary }
[Your first workflow](tutorial.md){ .md-button }

</div>

![The Fleur terminal view of a running pipeline: steps with progress bars, the task list, and the details of the selected task](assets/tui-dark.png#only-dark){ .shot }
![The Fleur terminal view of a running pipeline: steps with progress bars, the task list, and the details of the selected task](assets/tui-light.png#only-light){ .shot }

## Start a run from a samplesheet

Every workflow input is a command-line flag, so you don't have to write a job
file. An array of samples takes a CSV, or a file pattern:

```bash
cwl-runner variants.cwl --reference ref.fasta --samples samplesheet.csv
cwl-runner variants.cwl --reference ref.fasta --samples 'fastq/*_R{1,2}.fastq.gz'
```

[Giving a workflow its inputs](inputs.md)

## Fix a problem and carry on

When a task fails, Fleur tells you which one, why, and where its files are.
Fix the problem and resume: finished tasks whose inputs and command haven't
changed are reused.

```bash
cwl-runner --resume variants.cwl --reference ref.fasta --samples samplesheet.csv
```

[Resume and rerun](resume.md)

## Move to the cluster without editing the workflow

Where and how tasks run lives in a config file, not in the CWL. One profile
switches a pipeline to SLURM and Apptainer, sets resources per step, and
retries tasks that ran out of memory with more of it.

```bash
cwl-runner -p hpc variants.cwl --reference ref.fasta --samples samplesheet.csv
```

[SLURM clusters](slurm.md)

## Standard workflows, in and out

Fleur passes all 378 tests of the official CWL v1.2 conformance suite. The
workflows you write for it are plain CWL that other runners can run too, and
you can use existing CWL tools directly from their URLs.

[CWL support](cwl-support.md) · [Coming from Nextflow](nextflow.md)

## For Clojure programmers

Fleur is written in Clojure, and a run is a value you can hold: start one from
the REPL, navigate from a result back to the task that made it, and rerun it
with a change.

[Runs from the REPL](repl.md)
