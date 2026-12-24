# Resume and rerun

Fleur records every run in the work directory. When you run a workflow again,
it can reuse any task whose inputs and command haven't changed.

## Resume the last run

Add `--resume` to the command you ran before:

```bash
cwl-runner --resume workflow.cwl job.yml
```

The plain log marks reused tasks with `↺ … (cached)`, and the summary at the
end counts them: `2 tasks executed, 2 cached`.

To resume from an older run, give its name or id:

```bash
cwl-runner --resume brave_curie workflow.cwl job.yml
```

Use the same work directory each time. It's `./work` unless you set
`--workdir` or `FLEUR_WORKDIR`.

## Rerun without retyping the command

`--rerun` repeats a run with the command line it was started with, and resumes
from it. Start it from the directory where the run was started:

```bash
cwl-runner --rerun last
cwl-runner --rerun brave_curie
```

In the [terminal view](tui.md), `r` does the same for the run on screen.

## Force a step to run again

`--from` runs a step again even though nothing about it changed, along with
whatever depends on its new outputs:

```bash
cwl-runner --rerun last --from align
```

It accepts patterns, such as `--from 'per_sample/*'`, and can be repeated.

## What makes a task run again

A task is reused only if all of this is the same:

- the tool's description;
- its input values, and the path, size and modification time of its input
  files;
- the command line, environment and container image that result;
- its recorded output files, which must still be there, unchanged.

These don't matter: a step's CPUs, memory or time limit (unless the command
uses them), its tag, and the order of samples in an array. So you can give a
step more memory, or add samples, and keep what's done.

### When files are copied or touched

A copied file has a new modification time, so its tasks run again. To compare
files by content instead, use `--cache deep`. It reads every input file, so
it's slower to start with large data. Use it for both the original run and the
resumed one: tasks recorded in one mode aren't found in the other.

```bash
cwl-runner --cache deep --resume workflow.cwl job.yml
```

## Free up space

There's no clean-up command yet. Deleting the work directory is safe once you
have your outputs in `--outdir`, but the runs in it can't be resumed or
inspected afterwards.
