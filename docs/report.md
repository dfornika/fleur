# Run reports

A report is a single HTML file describing a run. It opens in any browser,
offline, so you can email it or keep it with the results.

![A run report: summary, timeline, and resources per step](assets/report-light.png#only-light){ .shot }
![A run report: summary, timeline, and resources per step](assets/report-dark.png#only-dark){ .shot }

## Make one

From the directory you started the run in:

```bash
fleur report                          # the latest run
fleur report brave_curie -o run.html  # another one, by name or id
```

Without `-o`, the file is named after the run, such as `brave_curie.html`.

To have one written whenever a run ends, whether it succeeded or failed, add
`--report`:

```bash
fleur run --report run.html workflow.cwl --samples samplesheet.csv
```

If the run used `-w`, give the same `-w` here. This also works while a run is
still going, and shows how far it has got.

## What's in it

- **Summary**: how long the run took, how many tasks ran or were reused, and
  how much of the reserved CPU time was used.
- **What went wrong**: the tasks that failed, with the end of their error
  output.
- **Timeline**: a bar for each task while it was running. Gaps between steps
  show what the rest of the run was waiting for.
- **Steps and resources**: how long each step's tasks waited and ran, and the
  CPU and memory they used next to what they asked for.
- **Tasks**: every task, to search and sort. Click one for its work directory
  and error output.
- **About this run**: the command, configuration profiles and directories, then
  the output files.

## Tuning what steps ask for

Asking a cluster for less usually means a shorter wait. In **Steps and
resources**, a step that used 3 GiB of the 64 GiB it asked for can ask for much
less. One marked "close to its limit" should ask for more. Set new values in
[the configuration](config.md):

```yaml title="fleur.yml"
steps:
  "*call":
    cpus: 2
    mem: 8G
```

CPU and memory are measured with GNU `time`, so they are missing where
`/usr/bin/time` isn't installed, and for tasks run with Docker.

## A table of the tasks

For a spreadsheet or a script, `fleur trace` gives a run's tasks as
tab-separated text, one row per task:

```bash
fleur trace                           # the latest run
fleur trace brave_curie -o trace.txt  # another one, to a file
fleur trace --raw                     # plain numbers, for calculating with
```

Add `--trace trace.txt` to `fleur run` to have it written when the run ends,
whether it succeeded or failed.

The format is that of Nextflow's trace file, so scripts that read those should
work if they find columns by name. Its default columns come first:

| column | |
|---|---|
| `task_id` | the task's number, in the order they were submitted |
| `hash` | the start of its [work directory](workdir.md)'s name |
| `native_id` | its SLURM job id |
| `name` | its step, with the scatter index and the [tag](tags.md) |
| `status` | `COMPLETED`, `FAILED`, `CACHED`, `ABORTED`, or while the run is going `SUBMITTED` or `RUNNING` |
| `exit` | its exit status |
| `submit` | when it was submitted |
| `duration` | from being submitted to its end, so including any wait |
| `realtime` | how long the tool itself ran |
| `%cpu` | the CPU it used; 400% is four cores kept busy |
| `peak_rss` | the most memory it used |
| `peak_vmem`, `rchar`, `wchar` | always `-`: Fleur doesn't measure these |

Then come `process` (the step, without scatter indices), `tag`, `attempt`,
`cpus`, `memory` and `time` (what it asked for), `start`, `complete` and
`workdir`.

A `-` means that the value isn't known. CPU and memory are missing for the same
tasks as [in a report](#tuning-what-steps-ask-for). A task that failed and was
retried has a row for each attempt. A task reused by `--resume` is `CACHED`: it
has no times of its own, and its `realtime`, `%cpu` and `peak_rss` are from
when it ran.

With `--raw`, times are in milliseconds (`submit`, `start` and `complete` count
from 1970), sizes are in bytes, and `%cpu` has no percent sign.

## Before you share one

A report contains the command line, file paths, task tags (often sample names)
and the error output of failed tasks. Check that these are fine for whoever
will read it.
