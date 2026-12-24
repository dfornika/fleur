# Work directory

Fleur keeps everything about your runs in one directory: `./work`, or wherever
`--workdir`, `FLEUR_WORKDIR` or `workdir` in the [configuration](config.md)
points. Resuming and inspecting old runs both depend on it.

```text
work/
├── 28/7c1ff89bbe755f1e142d84b2c04d52/    one directory per task
├── 6c/d2612bd1dcb29bf670cc0c77a77a21/
├── sif/                                  converted Apptainer images
└── .fleur/
    ├── runs/<run-id>/                    one directory per run
    └── remote/                           tools downloaded from URLs
```

## Task directories

| file | contents |
|---|---|
| `.command.sh` | the tool's command line |
| `.command.run` | the full job script: environment, container, and `#SBATCH` lines on SLURM |
| `.command.out`, `.command.err` | the tool's standard output and error, unless the tool saves them to a file of its own |
| `.command.log` | output of the job script itself, such as SLURM's messages |
| `.command.usage` | time, CPU and memory used (not with Docker) |
| `.exitcode` | the tool's exit status |
| `.task.edn` | the task's details, such as its resources and SLURM job id |
| `.outputs.edn` | the recorded outputs, used by `--resume` |
| `out/` | the tool's working directory, where it writes its outputs |
| `tmp/` | its temporary directory |

## Run directories

| file | contents |
|---|---|
| `run.edn` | the run's name, status, times and command line |
| `inputs.json` | the inputs it started with, as a job file you can run again |
| `outputs.json` | the workflow's outputs, if it succeeded |
| `events.jsonl` | everything that happened, one event per line |
| `cache/` | the index `--resume` uses to find finished tasks |
| `control.json` | while the run is going: how to connect to it ([control protocol](protocol.md)) |

## Final outputs

Without `--outdir`, the workflow's outputs stay in the directories of the tasks
that made them, and `outputs.json` says where. With `--outdir DIR` they're
also placed in `DIR`, as hard links where possible, so they take no extra
space.
