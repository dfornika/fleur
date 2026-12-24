# Running Fleur on a SLURM cluster (with Apptainer)

Fleur runs on the cluster's login/submit node as a single JVM process. It
submits one SLURM job per CWL task (CommandLineTool invocation). The
workflow logic, ExpressionTools and `when` guards run inside that process.
Containers (DockerRequirement) run with Apptainer on the compute nodes.

## 1. Install

[Install Fleur](install.md) on the submit node, which needs Java 21 or newer.
The compute nodes need whatever the tools need: Apptainer (or Singularity)
for containerized tools.

## 2. Configure a profile

Put this in `~/.config/fleur/config.yml` (or `~/.fleur/config.yml`, or
`fleur.yml` in your project directory).
See [config.md](config.md) for every option.

```yaml
profiles:
  hpc:
    executor: slurm
    workdir: /scratch/me/fleur-work        # MUST be on a shared filesystem
    slurm:
      partition: compute
      account: mylab
      queueSize: 200                       # at most 200 of our jobs queued at once
      submitRateLimit: 20/1min             # be nice to slurmctld
      pollInterval: 15s
    container:
      engine: apptainer
      apptainer:
        cacheDir: /shared/containers/sif   # SIF cache, readable from compute nodes
    retry:
      maxRetries: 2                        # retry OOM / time-out / node failures
      maxMemory: 500G
    steps:
      "*":     {time: 12h}                 # default wall time
      "bwa*":  {cpus: 16, mem: 64G}
      "sort*": {mem: 32G}                  # add `partition: <name>` only if your site has one
```

Partition, account and qos names are site-specific: use the ones `sinfo` and
`sacctmgr show assoc user=$USER` list on your cluster. Before submitting
anything, Fleur checks every partition named in the config against `sinfo`
and stops with an error naming the offending setting, e.g.
`partition "bigmem" (from steps."sort*") does not exist on this cluster
(available: prod)`.

Check what Fleur will use:

```bash
fleur run -p hpc --show-config
```

How resources map to SLURM:

| SLURM option | comes from |
|--------------|------------|
| `--cpus-per-task` | ResourceRequirement `coresMin` (step `cpus` overrides) |
| `--mem` | `ramMin` in MiB (step `mem` overrides) |
| `--time` | ToolTimeLimit or step `time` |
| `--gres=gpu:N` | step `gpus` or cwltool `CUDARequirement` |
| `--partition`/`--account`/`--qos` | the `slurm` section, overridden per step |
| extra options | `clusterOptions` |

Without ResourceRequirement a task asks for 1 CPU and 256 MiB. Without a time
it gets the partition's default wall time.

A ToolTimeLimit is enforced by the job script itself (`timeout`), to the
second. The job's `--time` is set a little higher (+10%, at least one minute)
as a hard backstop.

## 3. Run

Run from a login node, inside `tmux`/`screen` (the Fleur process must keep
running while the jobs run), or submit Fleur itself as a long, small job:

```bash
fleur run -p hpc --outdir results/ workflow.cwl job.yml > outputs.json
```

stderr shows progress: on a terminal, a live view of the steps with the
counts of pending/running SLURM jobs; otherwise (or with `--no-progress`)
one line per event, and a final summary. stdout gets the
output object as JSON. Final outputs are copied (hard-linked where possible)
into `--outdir`.

Images are pulled (converted to SIF) on the submit node *before* the jobs that
need them are submitted, once per image. Many tasks or runs can share one
cache safely. Compute nodes only read the SIF.

`Ctrl-C` cancels the run: every job Fleur submitted is `scancel`ed.

## 4. Resume

Every run is recorded in the work directory. After a failure (or Ctrl-C), fix
the problem and resume. Tasks whose inputs, command and container are
unchanged are reused, not resubmitted:

```bash
fleur run -p hpc --resume workflow.cwl job.yml          # resume the last run
fleur run -p hpc --resume brave_curie workflow.cwl job.yml   # a specific run
```

Changing only resources (e.g. more `mem` in the config) does not invalidate
cached tasks.

## 5. Debug a failed task

The error names the step, the SLURM job id, the reason and the task's work
directory:

```
fleur error: align/3 failed (exit 137, oom) on attempt 3
  job: 4711 (OUT_OF_MEMORY)
  work dir: /scratch/me/fleur-work/3f/9a1c...
  stderr (last lines): ...
```

In the work directory:

| file | contents |
|------|----------|
| `.command.run` | the job script: `#SBATCH` header, environment, container invocation |
| `.command.sh` | the tool's command line |
| `.command.err` / `.command.out` | the tool's stderr / stdout |
| `.command.log` | the job's own output (slurmstepd messages, e.g. memory/time kills) |
| `.exitcode` | the tool's exit status |
| `.task.edn` | everything about the task, including `:slurm-job-id` and resources |
| `out/`, `tmp/` | the tool's working directory and TMPDIR |

To reproduce by hand:

```bash
cd /scratch/me/fleur-work/3f/9a1c...
sbatch .command.run            # the same job again
bash .command.run              # or run it right here (outside SLURM)
sacct -j 4711 -o JobID,State,ExitCode,MaxRSS,Elapsed
```

`--log-file run.edn` writes a detailed log: every command, job id, state
change and retry. `-v` shows commands on stderr.

Add `--watch` to follow the run in the [terminal view](tui.md#start-and-watch).
The run then also survives a dropped connection to the login node, as long as
your site doesn't end people's processes when they log out.

To see how much of the memory and cores you asked for each step really used,
make a [report](report.md) with `fleur report`.

## Troubleshooting

- **Jobs fail immediately, or `.exitcode` "did not appear"**: the work
  directory is not visible on the compute nodes. Use a shared filesystem
  (Fleur warns if the work dir is under `/tmp`). On a slow NFS, raise
  `slurm.exitcodeReadTimeout`.
- **`sbatch failed ... Invalid account or partition`**: set
  `slurm.account`/`slurm.partition`, or a step's `partition`.
- **`squeue failed N times in a row`**: a busy controller. Fleur keeps
  waiting and retrying; raise `pollInterval` on very busy clusters.
- **No accounting (`sacct` errors)**: fine. Fleur falls back to
  `scontrol show job` for the state of finished jobs.
- **Apptainer: `failed to open /dev/fuse: Permission denied`**: the node
  cannot mount SIF images unprivileged via FUSE. Ask your admins (Apptainer
  needs `/dev/fuse` access or a setuid install), or add
  `runOptions: "--unsquash"` (extracts the image to a temporary sandbox; slower).
- **Apptainer as root: `Requesting capability set ... while permitted
  capability set is ...`**: running as root inside a restricted container
  (not typical on a cluster). Set `root default capabilities = no` in
  `/etc/apptainer/apptainer.conf`.
- **Apptainer: network errors from `--net --network none`**: old
  Singularity versions may reject it. Set `container.apptainer.network: host`
  (tools then get the node's network even without NetworkAccess).
- **Pulls fail with `429 Too Many Requests`**: Docker Hub rate limits. Fleur
  retries with backoff. Pre-pull into the cache (`apptainer pull
  <cacheDir>/<name>.sif docker://image`; the name is the image with `/` and `:`
  replaced by `-`, e.g. `quay.io-biocontainers-samtools-1.17--h00cdaf9_0.sif`),
  or point `dockerPull` at a mirror.
- **GPU tools**: request GPUs with a step `gpus: 1` (or `CUDARequirement`);
  Fleur adds `--gres=gpu:1` and `apptainer --nv`. If your site uses `--gpus`
  or a GPU partition, put it in that step's `clusterOptions`/`partition`.

## Trying it locally

`scripts/dev-slurm.sh install && scripts/dev-slurm.sh start` sets up a
throwaway single-node SLURM (as root, Ubuntu). It is the setup Fleur's SLURM
support was developed against.
