# Task tags (`fleur:tag`)

A **tag** is a short, per-task name, such as a sample id or a reference
accession. Fleur shows it next to the task's label, in the same way as
Nextflow's `tag` directive:

```
↺ stats/2 (sampleC) (cached)
✗ align/0/bwa (sampleA) exited 1 (work dir: …)
```

CWL has nothing like this. A process or step `label` is a fixed string, the
same for every scatter job. Fleur therefore adds it as a namespaced extension
field. The CWL spec allows such fields for "fields related to GUI
presentation", and other runners ignore them, so a tagged document stays
portable.

## In the document

Declare the namespace, then put `fleur:tag` on a step or on a tool. It is an
expression, like `valueFrom`:

```yaml
$namespaces:
  fleur: https://github.com/fleur-cwl/fleur#

steps:
  align:
    run: align-sample.cwl
    scatter: sample
    fleur:tag: $(inputs.sample.id)
    in: {sample: samples, reference: index/reference}
    out: [bam]
```

Workflows that declare the earlier URI, `https://github.com/dfornika/fleur#`,
keep working.

- **On a step**, the expression sees the step's input object, as `when` does,
  and is evaluated per scatter job. Every task the step runs gets the tag,
  including all the tasks of a sub-workflow, unless an inner step has a tag
  of its own.
- **On a tool** (`CommandLineTool`), the expression sees the tool's inputs.
  It applies wherever the tool runs without a step tag.
- An expression that fails or yields null logs a warning and leaves the task
  untagged. A tag never fails a run. A non-string value is rendered as JSON.

## In the config

To tag a task without editing the document, add `tag` to its [`steps`
settings](config.md#steps-per-step-settings):

```yaml
steps:
  align: {tag: "$(inputs.sample.id)"}
```

A config `tag` wins over the step's tag, which wins over the tool's.

## Where tags show up

- **CLI log lines:** cached, failed and retried tasks; with `-v`, task
  start/finish, stderr; failure messages.
- **Live progress (the default on a terminal):** each running step names the
  tag of its latest task in flight, including those of a scattered
  sub-workflow: `● per_sample/call  11/100  4m05s   8 running  3 waiting   sample042 chr2`.
- **Event log and control protocol:** the `tag` field of the `task-start`,
  `task-done`, `task-cached`, `task-outputs`, `task-retry`, `task-running`,
  `task-state` and
  `tool-failed` events, and `:tag` on the task in the run's state.
- **TUI:** the task table and the stderr pane title.
- **SLURM:** the job name (`<step>-<tag>`, e.g. `align-sampleC`), so `squeue` shows the
  tag.
- **Lookups:** `api/tasks`/`api/task`, `rerun!`'s `:from`, and config `steps`
  globs match the tag itself (`sampleC`, `sample*`) and `step:tag`
  (`stats:sampleC`). For example, give one large sample more memory:
  `steps: {"align:bigSample": {mem: 64G}}`.

Tags are for display and lookup only. They are not part of the cache key,
so editing a tag does not rerun anything on `--resume`.
