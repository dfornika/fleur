# Command line

```text
cwl-runner [options] <document.cwl> [<job.json|job.yml>] [--<input> value ...]
```

Fleur's options go before the document, and the workflow's own inputs after it.
`cwl-runner <document.cwl> --help` lists those inputs. See
[Giving a workflow its inputs](inputs.md).

## Outputs

| option | |
|---|---|
| `-o`, `--outdir DIR` | put the final outputs in `DIR` (default: leave them in the work directory) |
| `--outputs FILE` | write the JSON description of the outputs to `FILE` |

Without `--outputs`, the JSON goes to standard output when that is piped or
redirected. In a terminal it goes to `outputs.json`, in `--outdir` or else the
current directory.

## Resuming

| option | |
|---|---|
| `--resume [RUN]` | reuse unchanged tasks of the last run, or of `RUN` (a name or id) |
| `--rerun RUN` | repeat `RUN` (or `last`) with its own command line, resumed from it |
| `--from STEP` | with `--resume` or `--rerun`, run `STEP` again even if unchanged (repeatable) |
| `--cache MODE` | compare input files by path, size and time (`standard`) or by contents (`deep`) |

See [Resume and rerun](resume.md).

## Reports

| option | |
|---|---|
| `--report FILE` | write an [HTML report](report.md) of the run to `FILE`, which must end in `.html` |
| `--run RUN` | with `--report` and no document, report on this past run (default: the last one) |

## Where and how tasks run

| option | |
|---|---|
| `-w`, `--workdir DIR` | the [work directory](workdir.md) (default: `$FLEUR_WORKDIR`, else `./work`) |
| `--executor NAME` | `local` (default) or `slurm` |
| `--container-engine NAME` | `docker` (default), `apptainer`, `singularity` or `none` |
| `--max-cores N` | cores to use at once on this machine (default: all) |
| `--max-ram MIB` | memory to use at once on this machine, in MiB (default: all) |
| `--max-retries N` | retry failed tasks up to `N` times |

## Configuration

| option | |
|---|---|
| `-c`, `--config FILE` | read settings from `FILE` (repeatable) |
| `-p`, `--profile NAMES` | apply these profiles, separated by commas |
| `--no-config` | ignore your personal configuration and `./fleur.yml` |
| `--show-config` | print the settings in effect, and exit |

See [Configuration](config.md).

## Inputs

| option | |
|---|---|
| `--sheet FILE` | fill several array inputs from the columns of one samplesheet |
| `--map COL=INPUT,...` | with `--sheet`, which column fills which input |
| `--make-template` | print a job file to fill in, and exit |
| `--make-samplesheet INPUT` | print the header of a samplesheet for `INPUT`, and exit |

## What you see

| option | |
|---|---|
| `--progress`, `--no-progress` | turn the live view on or off (default: on in a terminal) |
| `-v`, `--verbose` | also print commands and task details |
| `-q`, `--quiet` | print only warnings and errors |
| `--log-file PATH` | write a detailed log to `PATH` |

## Other

| option | |
|---|---|
| `--backend NAME` | how CWL documents are loaded: `cwljava` (default), `clojure` or `schema-salad-tool` |
| `--no-control-socket` | don't let the terminal view connect to this run |
| `-h`, `--help` | show the options, or a document's inputs |
| `-V`, `--version` | show the version |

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
| `FLEUR_JAR` | the jar that `cwl-runner` runs |
| `FLEUR_JAVA_OPTS` | extra options for Java, such as `-Xmx4g` |
| `FLEUR_HOME` | the directory of your personal `config.yml` |
| `NO_COLOR` | set to anything to turn colours off |
