# Command line

| command | |
|---|---|
| `fleur run WORKFLOW` | run a workflow |
| `fleur watch [RUN]` | [watch a run](tui.md) in the terminal |
| `fleur runs` | list the runs so far |
| `fleur rerun [RUN]` | [run again](resume.md), reusing what hasn't changed |
| `fleur report [RUN]` | write an [HTML report](report.md) of a run |
| `fleur trace [RUN]` | print a [table of a run's tasks](report.md#a-table-of-the-tasks) |
| `fleur inputs WORKFLOW` | show a workflow's [inputs](inputs.md), or make a job file |
| `fleur help COMMAND` | show a command's options |
| `fleur version` | show the version |

`RUN` is a run's name or id, or the start of its id. Without it, you get the
latest run. Runs are kept in the [work directory](workdir.md): if you gave
`fleur run` a `-w`, give the same one to the other commands.

## `fleur run`

```text
fleur run [options] <document.cwl> [<job.json|job.yml>] [--<input> value ...]
```

Fleur's options go before the document, and the workflow's own inputs after it.
See [Giving a workflow its inputs](inputs.md).

### Watching

| option | |
|---|---|
| `--watch` | open the [terminal view](tui.md#start-and-watch) on the run, which goes on in the background |

### Outputs

| option | |
|---|---|
| `-o`, `--outdir DIR` | put the final outputs in `DIR` (default: leave them in the work directory) |
| `--outputs FILE` | write the JSON description of the outputs to `FILE` |

Without `--outputs`, the JSON goes to standard output when that is piped or
redirected. In a terminal it goes to `outputs.json`, in `--outdir` or else the
current directory.

### Resuming

| option | |
|---|---|
| `--resume [RUN]` | reuse unchanged tasks of the last run, or of `RUN` (a name or id) |
| `--from STEP` | with `--resume`, run `STEP` again even if unchanged (repeatable) |
| `--cache MODE` | compare input files by path, size and time (`standard`) or by contents (`deep`) |

See [Resume and rerun](resume.md).

### Where and how tasks run

| option | |
|---|---|
| `-w`, `--workdir DIR` | the [work directory](workdir.md) (default: `$FLEUR_WORKDIR`, else `./work`) |
| `--executor NAME` | `local` (default) or `slurm` |
| `--container-engine NAME` | `docker` (default), `apptainer`, `singularity` or `none` |
| `--max-cores N` | cores to use at once on this machine (default: all) |
| `--max-ram MIB` | memory to use at once on this machine, in MiB (default: all) |
| `--max-retries N` | retry failed tasks up to `N` times |

### Configuration

| option | |
|---|---|
| `-c`, `--config FILE` | read settings from `FILE` (repeatable) |
| `-p`, `--profile NAMES` | apply these profiles, separated by commas |
| `--no-config` | ignore your personal configuration and `./fleur.yml` |
| `--show-config` | print the settings in effect, and exit |

See [Configuration](config.md).

### Inputs

| option | |
|---|---|
| `--sheet FILE` | fill several array inputs from the columns of one samplesheet |
| `--map COL=INPUT,...` | with `--sheet`, which column fills which input |

### What you see

| option | |
|---|---|
| `--progress`, `--no-progress` | turn the live view on or off (default: on in a terminal) |
| `-v`, `--verbose` | also print commands and task details |
| `-q`, `--quiet` | print only warnings and errors |
| `--report FILE` | write an [HTML report](report.md) to `FILE` when the run ends |
| `--trace FILE` | write a [table of the run's tasks](report.md#a-table-of-the-tasks) to `FILE` when the run ends |
| `--log-file PATH` | write a detailed log to `PATH` |

### Other

| option | |
|---|---|
| `--backend NAME` | how CWL documents are loaded: `cwljava` (default), `clojure` or `schema-salad-tool` |
| `--no-control-socket` | don't let the terminal view connect to this run |
| `-h`, `--help` | show the options, or a document's inputs |
| `-V`, `--version` | show the version |

## `fleur rerun`

| option | |
|---|---|
| `--watch` | open the terminal view on it |
| `--from STEP` | run `STEP` again even if unchanged (repeatable) |
| `--report FILE` | write a report when it ends |
| `--trace FILE` | write a table of its tasks when it ends |
| `-w`, `--workdir DIR` | the work directory |

It also takes the options of `fleur run`, but the run's own ones win.

## `fleur report`

| option | |
|---|---|
| `-o`, `--output FILE` | the file to write, ending in `.html` (default: named after the run) |
| `-w`, `--workdir DIR` | the work directory |

## `fleur trace`

| option | |
|---|---|
| `-o`, `--output FILE` | write the table to `FILE` (default: print it) |
| `--raw` | plain numbers: times in milliseconds, sizes in bytes |
| `-w`, `--workdir DIR` | the work directory |

## `fleur inputs`

| option | |
|---|---|
| `--template` | print a job file to fill in |
| `--samplesheet INPUT` | print the header of a samplesheet for `INPUT` |

## `cwl-runner`

`cwl-runner` is `fleur run` under the name that other CWL tools expect. It
takes the same options, and has some for what `fleur` does with subcommands:
`--rerun RUN`, `--report FILE --run RUN`, `--trace FILE --run RUN`, `--make-template` and
`--make-samplesheet INPUT`.

## Exit status

| status | meaning |
|---|---|
| 0 | the run succeeded |
| 1 | the run failed, or the document couldn't be loaded |
| 2 | the options, inputs or configuration were wrong, and nothing ran |

## Environment variables

| variable | |
|---|---|
| `FLEUR_WORKDIR` | the default work directory |
| `FLEUR_JAR` | the jar that `fleur` and `cwl-runner` run, instead of the installed one |
| `FLEUR_JAVA_OPTS` | extra options for Java, such as `-Xmx4g` |
| `FLEUR_HOME` | the directory of your personal `config.yml` |
| `NO_COLOR` | set to anything to turn colours off |
