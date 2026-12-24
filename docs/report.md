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

## Before you share one

A report contains the command line, file paths, task tags (often sample names)
and the error output of failed tasks. Check that these are fine for whoever
will read it.
