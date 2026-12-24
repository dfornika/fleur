# Containers

A tool that needs particular software names a container image in its CWL file:

```yaml
hints:
  DockerRequirement:
    dockerPull: quay.io/biocontainers/samtools:1.17--h00cdaf9_0
```

Fleur pulls the image the first time it's needed, makes the tool's inputs
available inside the container, and collects the outputs.

## Choose an engine

| `--container-engine` | |
|---|---|
| `docker` | the default |
| `apptainer` | for clusters, and machines where you can't use Docker |
| `singularity` | the older name for Apptainer |
| `none` | ignore images and use the software installed on this machine |

```bash
cwl-runner --container-engine apptainer workflow.cwl job.yml
```

To make a choice permanent, set it in your
[configuration](config.md):

```yaml title="~/.config/fleur/config.yml"
container:
  engine: apptainer
```

The CWL file doesn't change: Apptainer uses the same `dockerPull` image, which
Fleur converts once and keeps.

## Where Apptainer images are kept

Converted images go to `sif/` in the work directory. To share them between
projects or people, set a directory for them:

```yaml
container:
  engine: apptainer
  apptainer:
    cacheDir: /shared/containers/sif
```

On a cluster, the compute nodes must be able to read it.

## What the tool can see

- **Files:** only its declared inputs, read-only, and its own output and
  temporary directories. To make something else available with Apptainer, such
  as a reference collection, add it to `container.apptainer.binds`.
- **Network:** none, unless the tool declares `NetworkAccess`:

  ```yaml
  requirements:
    NetworkAccess: {networkAccess: true}
  ```

- **User:** the tool runs as you, so you own its output files.

## Limits

Images come from `dockerPull` or `dockerImageId`. Building or loading one from
the CWL file (`dockerFile`, `dockerLoad`, `dockerImport`) isn't supported:
build the image yourself first.

For problems with Apptainer on a cluster, see
[SLURM troubleshooting](slurm.md#troubleshooting).
