# Fleur run configuration (`fleur.yml`)

Fleur reads YAML configuration in the spirit of `nextflow.config`. It decides
*where* and *how* tasks run: executor (local or SLURM), container engine,
per-step resources, and the retry policy. It never changes *what* a workflow
computes.

## Sources and precedence

Lowest precedence first; later sources override earlier ones (maps are merged
deeply):

1. Your defaults: `~/.config/fleur/config.yml` (`$XDG_CONFIG_HOME/fleur/config.yml`)
   if it exists, else `~/.fleur/config.yml`; `$FLEUR_HOME/config.yml` overrides both.
2. `./fleur.yml` in the current directory: project settings.
3. Each `-c/--config FILE`, in the order given.
4. Profiles selected with `-p/--profile a,b`, applied in that order on top of
   the merged result. A profile may be defined in any of the files above.
5. Command-line flags: `--executor`, `--container-engine`, `--max-retries`,
   `--max-cores`, `--max-ram`, `--workdir`, `--cache`.

`--no-config` skips sources 1 and 2. `--show-config` prints the effective
configuration (sizes in MiB, durations in seconds) and exits.

Config files are validated before anything runs. Every problem is reported
at once, with its key path and a hint:

```
cwl-runner: invalid config fleur.yml:
  - unknown key 'slurm.partiton' (did you mean 'partition'?); expected one of: account, clusterOptions, ...
  - slurm.queueSize: expected a positive integer, got 0
  - steps.align.mem: expected a memory size such as 512M, 32G or a number of MiB, got "lots"
```

## Value formats

| kind     | examples                                   | plain number means |
|----------|--------------------------------------------|--------------------|
| size     | `512M`, `32G`, `1.5 GB`, `64GiB`, `2T`     | MiB                |
| duration | `30s`, `10m`, `4h`, `1d`, `2h30m`, `01:30:00`, `1-00:00:00` | seconds |
| rate     | `10/1s`, `50/2min`, `100/1h`               | per second         |

Sizes use binary units: `1G` = 1024 MiB.

## Reference

```yaml
executor: local            # local (default) | slurm
workdir: /scratch/me/work  # task work directories (CLI default: ./work)
cache: standard            # standard (path+size+mtime) | deep (contents)

local:                     # the local executor's budget (default: the whole machine)
  maxCores: 8
  maxRam: 16G

slurm:
  partition: short         # default partition for every job
  account: mylab
  qos: normal
  clusterOptions: "--constraint=avx2 --exclusive"   # extra sbatch options (string or list)
  queueSize: 100           # max jobs of this run in the SLURM queue at once (default 100)
  submitRateLimit: 10/1s   # max sbatch calls per period (default: unlimited)
  pollInterval: 10s        # how often squeue is polled (default 10s)
  exitcodeReadTimeout: 270s  # how long to wait for a finished job's .exitcode
                             # to appear on the shared filesystem (default 270s)
  jobNamePrefix: fleur     # put before job names, which are <step>-<tag> (default: none)
  user: me                 # squeue -u (default: $USER)
  commands:                # override the SLURM commands (e.g. site wrappers)
    sbatch: sbatch
    squeue: squeue
    sacct: sacct
    scancel: scancel
    scontrol: scontrol

container:
  engine: apptainer        # docker (default) | apptainer | singularity | none
  apptainer:
    cacheDir: /shared/sif  # SIF image cache (default <workdir>/sif); must be on a
                           # filesystem the compute nodes can read
    binary: apptainer      # default: apptainer, else singularity, on the PATH
    runOptions: "--writable-tmpfs"  # extra `apptainer run`/`exec` options
    binds: ["/ref:/ref:ro"]         # extra bind mounts
    containall: true       # --containall (default true)
    cleanenv: true         # --cleanenv (default true)
    noEval: true           # --no-eval (default true): args/env reach the tool verbatim;
                           # false for an old Singularity without the flag
    network: isolate       # isolate (default): --net --network none unless the
                           # tool has NetworkAccess; host: never isolate
    nv: auto               # auto (default): --nv when the task asks for GPUs; always | never
    pullRetries: 3         # pull retries with backoff (Docker Hub 429s happen)
    pullTimeout: 1h
    dockerDaemonFallback: true  # if pulls fail, convert from a local Docker daemon

retry:
  maxRetries: 2            # default 0 (no retries)
  retryOn: [oom, timeout, node_fail, preempted]   # the default list
  memoryFactor: 2          # memory multiplier after an OOM kill (default 2)
  timeFactor: 2            # time-limit multiplier after a time-out (default 2)
  maxMemory: 256G          # escalation caps
  maxTime: 7d

steps:                     # per-step settings, matched by glob (see below)
  "align*":    {cpus: 8, mem: 32G, time: 4h, partition: bigmem}   # bigmem: an example; use a partition your site has
  "*/call_*":  {mem: 8G, maxRetries: 3, retryOn: [oom, timeout, 1]}
  gpu_step:    {gpus: 1, clusterOptions: "--constraint=a100"}

profiles:
  cluster:
    executor: slurm
    container: {engine: apptainer}
```

### `steps`: per-step settings

Each key is a glob. `*` matches any characters, including `/`, and `?`
matches one character. A glob is tested against these names:

- the step path (`outer/inner` for a step in a sub-workflow, without scatter
  indices),
- the innermost step name,
- the task label,
- for a task with a [tag](tags.md): the tag itself, and `<step>:<tag>` for the
  step path and for the innermost step name (`"align:sampleB": {mem: 32G}`).

Every matching glob applies, in file order, and later ones win. Settings:

| key | effect |
|-----|--------|
| `cpus`, `mem` | override ResourceRequirement `coresMin`/`ramMin`; `runtime.cores`/`runtime.ram` follow |
| `time` | override ToolTimeLimit |
| `gpus` | GPUs: SLURM `--gres=gpu:N`, apptainer `--nv` (cwltool's `CUDARequirement` also sets this) |
| `partition`, `account`, `qos` | SLURM options for this step; they override the `slurm` section |
| `clusterOptions` | extra sbatch options, appended to the `slurm` section's |
| `maxRetries`, `retryOn` | override the `retry` section for this step |
| `tag` | the task's [tag](tags.md), e.g. `"$(inputs.sample.id)"`. Overrides any `fleur:tag` in the document |

### `retry`: retries and resource escalation

A failed task is retried, up to `maxRetries` times, when the failure matches
`retryOn`. Retries work with every executor. `retryOn` takes exit codes and
these conditions:

- `oom`: killed for memory (SLURM OUT_OF_MEMORY, or exit 137 = SIGKILL);
- `timeout`: hit its time limit;
- `node_fail`: SLURM NODE_FAIL or BOOT_FAIL;
- `preempted`: SLURM PREEMPTED;
- `killed`: any of the above, or a CANCELLED job;
- `any`: every failure.

After an OOM kill the retry gets `memoryFactor` times the memory; after a
time-out it gets `timeFactor` times the time. Escalation compounds across
attempts and is capped by `maxMemory`/`maxTime`. Each attempt runs in a fresh
work directory, and the failed attempt's directory is kept for inspection.
A retried task keeps its cache key, so `--resume` still finds it.

## Example: SLURM + Apptainer profile

```yaml
# ~/.config/fleur/config.yml
profiles:
  hpc:
    executor: slurm
    workdir: /scratch/me/fleur-work      # env vars are not expanded: write the path out
    slurm:
      partition: compute
      account: mylab
      queueSize: 200
      submitRateLimit: 20/1min
    container:
      engine: apptainer
      apptainer:
        cacheDir: /shared/containers/sif
    retry:
      maxRetries: 2
      maxMemory: 500G
    steps:
      "*": {time: 12h}          # default wall time for every job
      "bwa*": {cpus: 16, mem: 64G}
```

```bash
cwl-runner -p hpc workflow.cwl job.yml
```
