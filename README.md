# <img src="docs/assets/flower.svg" alt="" width="32"> Fleur

Fleur runs [Common Workflow Language](https://www.commonwl.org/) (CWL)
pipelines on your laptop or a SLURM cluster.

- **See what's happening.** A live view of every step and task, with logs,
  files and time left.
- **Share the results.** One HTML file reports what ran, for how long, and
  with how much CPU and memory.
- **Recover from failures.** Fix the problem and resume; finished work is
  reused.
- **Skip the job file.** Start from a samplesheet, a file pattern or plain
  command-line flags.
- **Use the cluster.** One config profile adds SLURM, Apptainer, per-step
  resources and retries, without changing the workflow.
- **Stay portable.** Fleur passes all 378 tests of the CWL v1.2 conformance
  suite.

![The Fleur terminal view of a running pipeline](docs/assets/tui-dark.png)

## Try it

On Linux with Java 21 or newer (on ARM, use `arm64` in place of `amd64`):

```bash
mkdir -p ~/.local/share/fleur ~/.local/bin
curl -fL https://github.com/fleur-cwl/fleur/releases/latest/download/fleur-linux-amd64.tar.gz |
  tar -xz -C ~/.local/share/fleur --strip-components=1
ln -sf ~/.local/share/fleur/bin/* ~/.local/bin/
fleur run ~/.local/share/fleur/workflows/demo/demo.cwl --n 8 --min-secs 1 --max-secs 5
```

[Install](https://fleur-cwl.github.io/fleur/install/) has more, including
building from source.

## Documentation

- [Install](docs/install.md)
- [Your first workflow](docs/tutorial.md)
- [Example pipelines](docs/examples.md)
- [SLURM clusters](docs/slurm.md)
- [Coming from Nextflow](docs/nextflow.md)
- [All the guides and reference pages](docs/)

## Development

```bash
clojure -X:test                  # the Clojure tests
(cd tui && go test ./...)        # the terminal view's tests
scripts/conformance.sh           # the CWL conformance suite (needs cwltest)
```

[`CLAUDE.md`](CLAUDE.md) describes the architecture, and
[`docs/ROADMAP.md`](docs/ROADMAP.md) the plan.

## Licence

[MIT](LICENSE). A few parts are ported from other CWL projects under the Apache
License 2.0: see [`third-party/`](third-party/README.md).
