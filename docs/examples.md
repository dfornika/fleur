# Example pipelines

The repository's
[`workflows/`](https://github.com/dfornika/fleur/tree/main/workflows)
directory has complete pipelines with small test data. A release includes only
the demo, so get the rest from the repository, and run these commands from its
top directory:

```bash
git clone https://github.com/dfornika/fleur.git
cd fleur
```

| pipeline | what it shows | needs |
|---|---|---|
| [demo](#demo) | a many-task run with fake work and optional failures | `python3` |
| [read-qc](#read-qc) | one task per sample, then a report | `python3` |
| [variant-calling](#variant-calling) | a classic bwa, samtools and bcftools pipeline | containers |
| [multi-sample-variant-calling](#multi-sample-variant-calling) | a sub-workflow per sample, then joint calling | containers |
| [gene-detection](#gene-detection) | a BLAST search per gene, then a summary | containers |
| [remote-variant-calling](#remote-variant-calling) | built entirely from published tools, by URL | containers, network |

The commands for container pipelines use Apptainer. With Docker, leave out
`--container-engine apptainer`.

## demo

Tasks sleep instead of working, so you can watch a big run or practise
recovering from failures. You choose the number of samples and how long tasks
take:

```bash
cwl-runner workflows/demo/demo.cwl --n 24 --min-secs 5 --max-secs 30
```

With `--fail-rate 0.1`, about a tenth of the samples break. The
[demo's README](https://github.com/dfornika/fleur/tree/main/workflows/demo)
lists all its settings.

## read-qc

Statistics for each sample's reads, and a pass or fail report. It finishes in
seconds:

```bash
cwl-runner --outdir out workflows/read-qc/read-qc.cwl \
  --samples workflows/test-data/short-reads/samplesheet.csv
```

## variant-calling

Aligns one sample to a reference and calls variants:

```bash
cwl-runner --container-engine apptainer --outdir out \
  workflows/variant-calling/variant-calling.cwl \
  workflows/variant-calling/variant-calling-job.yml
```

## multi-sample-variant-calling

The shape of most cohort pipelines: index the reference once, align each
sample in parallel, then call variants across all of them.

```bash
cwl-runner --container-engine apptainer --outdir out \
  workflows/multi-sample-variant-calling/multi-sample-variant-calling.cwl \
  workflows/multi-sample-variant-calling/multi-sample-variant-calling-job.yml
```

## gene-detection

Searches a genome for each gene in a panel with BLAST:

```bash
cwl-runner --container-engine apptainer --outdir out \
  workflows/gene-detection/gene-detection.cwl \
  workflows/gene-detection/gene-detection-job.yml
```

## remote-variant-calling

Every step is a tool from
[bio-cwl-tools](https://github.com/common-workflow-library/bio-cwl-tools),
referenced by URL. See its
[README](https://github.com/dfornika/fleur/tree/main/workflows/remote-variant-calling)
for the command, and [Tools from a URL](cwl-support.md#tools-from-a-url) for
how that works.
