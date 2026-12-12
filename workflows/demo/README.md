# Demo: many samples, slow fake tools, optional failures

A pipeline-shaped workflow that does no real work. Use it to:

- watch a run (the TUI, `--progress`);
- try the REPL's fix-and-rerun loop;
- smoke-test an executor.

It runs anywhere with `python3`: no containers or data.

```
n ── samples ── per_sample (scatter, tagged by sample id) ── joint
                  qc → align → call   (a sub-workflow)
```

Each `work` task sleeps for a while, logs its progress to stderr, and then
writes `<sample>.<step>.txt`. The output holds the lines of its upstream
files plus one of its own, so the final files show each sample's lineage.
Every task in a sample's sub-workflow is [tagged](../../docs/tags.md) with
the sample's id.

| input | default | |
|-------|---------|-|
| `n` | 24 | number of samples (`sample001` …) |
| `min_secs`, `max_secs` | 5, 30 | range of task durations, in seconds |
| `fail_rate` | 0 | fraction of samples that fail (exit 3) at one of their steps |
| `flaky_rate` | 0 | chance that a task fails at random (exit 75); `fleur.yml` retries it |
| `seed` | `fleur` | changes which tasks are slow or fail |

Durations and `fail_rate` failures are deterministic: they follow from the
seed and the sample id. A rerun therefore behaves the same way.

## Watch a long run

From the repository root, run 100 samples, 8 at a time, with some transient
failures:

```bash
cwl-runner -c workflows/demo/fleur.yml --max-cores 8 workflows/demo/demo.cwl --n 100 --min-secs 10 --max-secs 60 --flaky-rate 0.05 --progress
```

Then attach the TUI from another terminal. It picks the latest run in the
work dir:

```bash
tui/fleur-tui -w work
```

## Fix and rerun

With `fail_rate`, the failure is in one task's command line only (a `--fail`
flag), so it behaves like a bug in one sample:

```bash
cwl-runner -c workflows/demo/fleur.yml workflows/demo/demo.cwl --n 24 --fail-rate 0.1
```

The run stops at the first failure, which is CWL's fail-fast. Every task
that finished before that is cached. To reuse those tasks, "fix" the run
with `--fail-rate 0` and add `--resume`. Only the failed sample's failed
step and everything downstream of it run again:

```bash
cwl-runner -c workflows/demo/fleur.yml --resume workflows/demo/demo.cwl --n 24 --fail-rate 0
```

The REPL equivalent:

```clojure
(def h (api/run! "workflows/demo/demo.cwl" {:n 24 :fail_rate 0.1}))
(api/failed h)                           ; the failed task, tagged with its sample
(api/rerun! h {:inputs {:fail_rate 0.0}})
```

Changing `n`, `seed` or the durations changes every task's command line,
so those reruns run everything again.
