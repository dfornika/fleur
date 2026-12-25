# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Fleur is a Clojure library for running Common Workflow Language (CWL) workflows. It currently provides functionality to parse, execute, and manage CWL CommandLineTools and ExpressionTools, with support for Docker containers and schema validation via schema-salad. It can also run static-DAG `Workflow` processes with scatter/gather, conditional (`when`) execution, multi-source `linkMerge`, and `pickValue`. Though most of that functionality is currently incomplete and not thoroughly tested.

## Architecture

The codebase is organized into these namespaces:

- `fleur.command-line-tool`: Core functionality for parsing CWL tools, binding inputs/outputs, and executing commands
- `fleur.expression`: Evaluation of CWL parameter references (`$(...)`) and
  JavaScript expressions (`$(...)`/`${...}`). Parameter references use a
  pure-Clojure walker; JavaScript is evaluated with Mozilla Rhino (language
  version 1.7 — its ES6 mode mis-handles e.g. `Array.apply`) and only when
  `InlineJavascriptRequirement` is in effect. String interpolation is a port
  of cwl-utils `scanner`/`interpolate`: surrounding whitespace is trimmed
  (except for InitialWorkDir entries), `\$(`/`\${`/`\\` escapes apply, and
  non-string results are spliced as Python-style `json.dumps` (`py-json-dumps`).
- `fleur.runtime`: Constructs the CWL `runtime` object (`outdir`, `tmpdir`,
  `cores`, `ram`, ...) exposed to expressions as `runtime.*`, honoring
  `ResourceRequirement`.
- `fleur.staging`: Resolves input File/Directory paths to absolute locations
  (decoding `file://`/percent-encoded locations, materializing File/Directory
  literals, populating CWL File metadata: `location`, `basename`, `dirname`,
  `nameroot`, `nameext`, `size`), stages inputs into the working directory,
  processes `InitialWorkDirRequirement`, and completes the final output object
  (`finalize-output`: `file://` location, `size`, `sha1$` checksum, deep
  Directory listing).
- `fleur.validate`: input/output type checks with readable errors, File
  `format` checks, requirement value checks and cwlVersion feature checks
  (see "Validation" under Runtime notes).
- `fleur.types`: Helpers over CWL type definitions (primitive names, DSL
  strings, schema maps, unions, `SchemaDefRequirement` named types): `kind`,
  `matches?`, `select-member`, `record-fields`, ... Code should use these
  rather than assume a type is a string/keyword.
- `fleur.preprocess`: Backend-swappable CWL document preprocessing API. The
  default `:cwljava` backend uses the schema-salad-generated Java SDK (loaded
  reflectively) for full-fidelity loading — `$import`/`$graph`, identifier/link
  resolution, type/secondaryFiles DSL — and adapts its object graph back into
  Fleur maps. A dependency-light native `:clojure` backend implements a pragmatic
  subset (type-DSL expansion + inputs/outputs normalization; errors on
  `$import`/`$graph`), and `:schema-salad-tool` shells out to the Python tool.
- `fleur.schema-salad`: Integration with schema-salad-tool (the
  `:schema-salad-tool` preprocessing backend) for full-fidelity CWL preprocessing.
- `fleur.docker`: Docker helpers — image resolution/pull, planning read-only
  input mounts + a read-write outdir/tmpdir mount, remapping input File paths to
  their in-container locations, and assembling the `docker run` argv. Used by
  the `:docker` engine of `fleur.container`.
- `fleur.task`: a **task** is a fully resolved CommandLineTool invocation as
  plain data (label, `:hash`/`:cache-key`, argv, env, stdin/stdout/stderr,
  staged entries, container spec, resources from ResourceRequirement/
  ToolTimeLimit, successCodes). `build` hashes the prepared tool, prepares its
  work dir, stages IWD/inputs into `out/`, evaluates the command line and writes
  the scripts; `run` submits it to the run's executor, checks the exit code and
  binds outputs from `out/`. `command-line-tool/run` = `prepare` + `task/run`.
  `:input-key` = SHA-256 over the canonical tool doc (schema-salad `_:<uuid>`
  blank-node ids stripped) + input values with File identity (path+size+mtime,
  or content with `--cache=deep`) + image; the work-dir `:hash` mixes it with
  the run's session id and the task path (step path + scatter index), so
  concurrent runs and identical scatter jobs never collide. `:cache-key`
  (`resolved-key`) is what `--resume` looks tasks up by: the input key plus the
  resolved argv, env, stdin identity/stdout/stderr, container spec (image,
  mounts, user, network, env), the content staged into `out/` (IWD), success
  codes, cache mode and `fleur.cache/format-version`, with the task's own
  work-dir path normalized away. A cache hit removes the freshly built
  (never-run) dir and returns the recorded outputs; every success is recorded.
  Tasks carry a `:tag` (`docs/tags.md`, Nextflow's `tag`): config
  `steps.<glob>.tag` > the enclosing step's `fleur:tag` (evaluated per job
  in `fleur.workflow`, passed down as `:fleur/tag` opts, inherited by
  sub-workflow tasks) > the tool's `fleur:tag`. Display/lookup only: in
  task events, log lines (`fleur.log/task-name`), SLURM job names and
  `fleur.config/step-candidates` (`tag`, `step:tag`); stripped from the
  cache key. cwljava extension fields in the `fleur:` namespace become
  `:fleur/<name>` keys (`fleur.preprocess`).
- `fleur.cache`: task caching for `--resume`. `record!` writes a successful
  task's bound outputs + output-file identities (size/mtime) to `.outputs.edn`
  and indexes it in the run's cache index
  (`<workdir>/.fleur/runs/<run-id>/cache/<hh>/<cache-key>.edn` → task dir);
  `lookup` consults the *resumed* run's index and accepts an entry only if the
  dir has a success `.exitcode`, a matching `.outputs.edn`, and every output
  file unchanged. Hits are re-indexed into the current run (resume chains
  work). Also `content-hash` (streamed SHA-256, memoized per path+size+mtime)
  and `tree-identity` for `--cache=deep`/Directories. Index (not session-id
  replay) so lookups survive scatter reordering and task-path changes.
- `fleur.history`: persistent run history under `<workdir>/.fleur/`:
  `runs/<run-id>/run.edn` (run id = session id, generated `adjective_scientist`
  name claimed atomically under `names/`, status, start/end, document, command
  line, cache mode, resumed-from, task counts, error) plus the run's cache
  index; `find-run` resolves `--resume` refs (last run / name / id / unique id
  prefix). All writes are atomic (temp file + rename); one directory per run
  so a later `fleur clean` can prune runs.
- `fleur.events`: a run's lifecycle as an event stream and its live state as
  a value. Every `fleur.log` event is also recorded (`record!`) into the
  current run's sink (`*sink*`, bound by `fleur.engine/with-run`, conveyed by
  the engine's virtual threads and the SLURM executor's threads): stamped
  `{:seq :t :event :data}`, folded into the run's state atom by the pure
  `apply-event`, and appended to `.fleur/runs/<id>/events.jsonl`, all under
  one lock. The state (run, counts, workflows/steps by path with scatter
  progress, tasks by work dir with status/exit/job id/queue state, images,
  warnings) uses only event timestamps, so `replay` of the file rebuilds the
  exact live state. Tasks carry provenance: `:inputs` (from `task-start`,
  or `task-cached` for a reused task)
  and `:outputs` (the `task-outputs` event after binding, also for cached
  tasks) as `fleur.task/file-manifest` entries (param, path, size, mtime,
  checksum), and `:usage` (`fleur.workdir/read-usage`: GNU time in
  `.command.run` writes `.command.usage`; not under Docker). A successful
  run records its output object (`run-outputs` → `[:run :outputs]`). The run context carries the sink as `:events`; library
  callers can pass their own atom as `:fleur.events/state`.
- `fleur.api`: the REPL/library API (see `docs/repl.md`). `run!` starts a
  run on a future and returns a `RunHandle` (fields read via `ILookup`, so
  handles survive a reload): `@h` = the live state with datafy/nav
  metadata, `status`, `result`, `error`, `cancel!` (via the engine's
  `::on-start` callback + `engine/cancel-run!`; run status `:cancelled`),
  `live` (an atom for Portal). Inputs: a map, a job file, or CLI input flags.
  `state-view`/`run-view`/`step-view`/`task-view`/`file-view` attach `nav`
  (every link is listed in `docs/repl.md`): run → steps/tasks → work-dir
  files → contents; final output or task input → producing task, task
  output → readers (`links`, memoized for the last state; published outputs
  are matched by name + checksum); step/task → CWL source; run ↔
  resumed-from/reruns. `nav-in` follows keys. Views add keys only once
  navigated into, so `@h` stays equal to the plain state (plus `:files`). `runs`/`load-run` (replayed history), `events`/`states`/`state-at`.
  6b: `tasks`/`task`/`failed` (step globs via `fleur.config/step-matches?`),
  `shell-cmd`, `rerun!` (handle `:spec` {:doc :inputs :opts} — past runs from
  `run.edn`/`inputs.json` — resumed from the run; `:from` →
  `:fleur.engine/force` step globs skip the cache lookup in `fleur.task`;
  `:steps` step-setting overrides; `:inputs` merged), `retry!` (task view
  meta `::run` → the JVM's handle registry or `load-run`).
- `fleur.report`: a run as one self-contained HTML file (`docs/report.md`;
  CLI `--report FILE`, with `--run RUN` for a past run; `api/report!`).
  `report-data` turns recorded events into plain data (times in ms since the
  run started; `:submit`/`:run`/`:end` separate waiting from running; failed
  tasks' stderr comes from the `tool-failed` events), `html` embeds it as JSON
  in `resources/fleur/report.html`, whose script draws the page. The page
  loads nothing from the network, and inserts text from the run only as text
  nodes. Written after success and failure alike; a problem writing it is a
  warning.
- `fleur.trace`: a run's tasks as TSV in the format of Nextflow's trace file
  (`docs/report.md`; `fleur trace [RUN] [-o FILE] [--raw]`, CLI `--trace FILE`,
  with `--run RUN` for a past run; `api/trace!`). `columns` are Nextflow's 14
  default ones, then more of its optional fields; unmeasured values are `-`
  (`peak_vmem`, `rchar`, `wchar` always). Built from the recorded events; a
  cached task's usage comes from its work dir.
- `fleur.files`: files as values for navigation (`view`): JSON/JSONL/EDN/
  YAML/CWL/CSV/TSV parsed (up to 8 MiB, else text), text (also `.gz`) capped,
  binaries described, directories as navigable maps.
- `fleur.source`: `find-source`, where a step/task path is defined: walks the
  raw YAML on disk now (steps as map or list, `$graph`, inline tools, URLs via
  the `fleur.remote` copy); nil when it cannot tell.
- `fleur.protocol` / `fleur.server`: the run control protocol (see
  `docs/protocol.md`). JSON-RPC 2.0, one JSON object per line, over a Unix
  socket per run (`.fleur/runs/<id>/control.sock`, or `$TMPDIR/fleur-<id>.sock`
  when too long; `control.json` names it; both removed at the end). Malli
  schemas are the contract: requests are validated (`check-request`,
  humanized `invalid params`), responses/notifications checked in tests,
  `docs/protocol.schema.json` generated by `write-json-schema!` (a test
  guards drift). Methods: `hello`, `snapshot`, `subscribe` (via
  `fleur.events/subscribe!`: backlog from the file + live listener under the
  sink lock), `unsubscribe`, `nav` (the `fleur.api` views, depth-limited),
  `read` (work-dir files only), `cancel`. Per-connection bounded queue +
  writer thread; stuck clients are dropped. Started by `fleur.engine` when
  `:fleur.engine/control-socket?` (CLI default; `--no-control-socket`;
  `api/run!` default; library off).
- `fleur.workdir`: Nextflow-style task directories
  `<workdir>/<hh>/<rest-of-hash>/` holding `.command.sh` (shell-quoted argv,
  `exec`ed), `.command.run` (self-contained bash wrapper: cd into `out/`,
  env, stdin/stdout/stderr redirection, container invocation, writes
  `.exitcode`), `.command.out`/`.command.err` (tool stdout/stderr unless
  redirected to named files in `out/`), `.command.log` (wrapper output),
  `.task.edn`, `.outputs.edn` (recorded outputs of a successful task, for
  `--resume`), `out/` (= runtime.outdir, cwd) and `tmp/` (= runtime.tmpdir).
  Rendering is pure; `write!` puts the files on disk.
- `fleur.executor`: the `Executor` protocol — `(submit! ex task)` →
  `CompletableFuture` of `{:task-id :exit :dir :start-ms :end-ms :run-msecs
  :timed-out?}`, `(cancel! ex task-id)`, `(shutdown! ex)`.
- `fleur.executor.local`: the local executor — runs `.command.run` via
  `ProcessBuilder` on virtual threads, admitting tasks against a cores/RAM
  budget (default: the machine; `:max-cores`/`:max-ram`); oversized requests
  are clamped with a warning; enforces ToolTimeLimit; cancel kills the process
  tree.
- `fleur.executor.slurm`: the SLURM executor. Inserts an `#SBATCH` header
  (`fleur.workdir/render-sbatch-header`: job name `<step>-<tag>`, e.g. `align-sampleC`,
  `--chdir`, output into `.command.log`, `--cpus-per-task`, `--mem`, `--time`,
  `--gres=gpu:N`, partition/account/qos/clusterOptions with per-step
  `:executor-opts`) into `.command.run` and submits it with
  `sbatch --parsable` from one submitter thread (a `queueSize` semaphore, a
  `submitRateLimit` gap, retries with backoff). One poller thread batches
  `squeue -h -t all -o '%i %T' -u <user>`. A job completes when it has left
  the queue and its `.exitcode` is visible (waiting up to
  `exitcodeReadTimeout` for NFS lag). For a job killed without `.exitcode`,
  the final state comes from squeue, then `sacct`, then `scontrol show job`,
  or from slurmstepd's kill message in `.command.log`; the result carries
  `:job-id`, `:state` and `:reason` (`:oom`/`:timeout`/`:node-fail`/
  `:preempted`/`:killed`/`:missing-exitcode`). Flaky polls are skipped.
  `cancel!`/`shutdown!` and a JVM shutdown hook (Ctrl-C) scancel. Before a run, `preflight!` checks every partition the config names
  (`slurm.partition`, `steps.*.partition`) against `sinfo` and fails fast
  naming the setting. Permanent sbatch errors (invalid partition/account/
  qos, unsatisfiable requests) fail at once instead of being retried. The
  poller reads `.exitcode` only after a job has left the queue (avoids
  caching a negative NFS lookup). Commands
  are configurable (`slurm.commands`); tests use the shims in
  `test/resources/fake-slurm/`. With a non-local executor, `.command.run`
  enforces ToolTimeLimit itself (`timeout -k 10`, `.timedout` marker) and
  SLURM `--time` is set 10% (at least 60s) higher as a backstop.
- `fleur.config`: run configuration (see `docs/config.md`). Sources:
  `~/.config/fleur/config.yml` (XDG) else `~/.fleur/config.yml` (`$FLEUR_HOME`
  overrides), then `./fleur.yml`, then each
  `-c FILE`, then `-p` profiles, then CLI flags. Validated into a normalized
  map: keyword keys as in YAML, sizes in MiB, durations in seconds, `steps` as
  an ordered `[glob settings]` vector. Errors carry the key path and a
  did-you-mean hint. `step-settings` (glob matching against the step path,
  the innermost step name and the label), `retry-policy`, `retryable?`. The
  run context carries it as `:config`. `fleur.task/build` applies the step
  settings (cpus/mem/time/gpus override ResourceRequirement and
  `runtime.cores`/`ram`; SLURM options go into `:executor-opts`).
  `fleur.task/run` implements retries for every executor: a failure matching
  `retryOn` reruns in a fresh work dir (the attempt is mixed into the hash,
  not the cache key), with memory × `memoryFactor` after an OOM (reason
  `:oom` or exit 137) and time × `timeFactor` after a time-out, capped.
- `fleur.apptainer`: the `:apptainer` container engine (methods in
  `fleur.container`). `ensure-sif!` converts a `docker://` image once into
  `<cacheDir>/<sanitized-image>.sif` (default `<workdir>/sif`). Concurrent
  pulls of one image are safe: a per-image in-JVM lock plus a file lock, a
  temp file, then an atomic rename. Pulls retry with backoff and fall back to
  `docker save` from a local daemon. Pulls run JVM-side (on the submit host,
  before SLURM submission). `exec-argv` renders the same plan as Docker:
  `apptainer run|exec --no-eval --containall --cleanenv --home <out>:<outdir> --pwd
  <outdir> --bind ...` (`--mount` for paths with `:`/`,`; `run` for
  Docker-derived images so ENTRYPOINT/CMD apply; `--no-eval` so the
  runscript does not re-`eval` the argv, which loses quotes, nor expand `$`
  in env values; `noEval: false` falls back to `SINGULARITY_NO_EVAL=1`). Env goes through
  `APPTAINERENV_*`/`SINGULARITYENV_*` (not `--env`, which splits on commas).
  `--net --network none` without NetworkAccess (works unprivileged), `--nv`
  for GPU tasks; `singularity` works as a fallback binary.
- `fleur.container`: the container-runtime seam. `plan` builds an
  engine-agnostic container spec (image, mounts as data, path-map, user,
  network?, env, container outdir/tmpdir, name); multimethods `prepare!`
  (pull), `wrap-argv` (prefix + tool argv for `.command.run`) and `kill-argv`
  (force-stop on cancel/time-out, e.g. `docker rm -f fleur-<hash>`) dispatch on
  `:engine` (`:docker`, `:apptainer`; `container.engine`/`--container-engine`,
  `none` = run DockerRequirement tools on the host; engine settings travel in
  the spec's `:engine-opts`). Under a container,
  `.command.run` puts the tool argv directly after the container prefix (no
  shell needed in the image); `.command.sh` is what runs locally.
- `fleur.engine`: run-level plumbing. `with-run` sets up one context per
  top-level run (executor, work dir, session id = run id, run name, cache
  mode, resume source, task counts, in-flight task set, root failure) carried
  in `opts` under `:fleur.engine/run`; nested processes reuse it. It records the
  run in `fleur.history`, resolves `:resume` (true = last run, or a run
  name/session id; library and CLI alike) and `:cache` (`:standard`/`:deep`),
  and logs `run-start!`/`run-summary!` (executed vs cached task counts). Provides the virtual-thread helpers (`async`, `after`, `await-all`) with
  fail-fast semantics, and `publish-outputs`, which copies (hard-links from the
  work dir) the final outputs into `:outdir` and rewrites the output object.
- `fleur.expression-tool`: Execution of `ExpressionTool` processes — evaluate
  the tool's `expression` against the bound inputs and map the resulting object
  onto the declared outputs.
- `fleur.process`: Uniform entry point that runs a CWL process by dispatching on
  its `class` (`CommandLineTool` / `ExpressionTool` / `Workflow`). `run` takes an
  already-parsed process; `run-file` preprocesses a CWL file (cwljava by default)
  and then runs it — the end-to-end entry point for a document on disk.
- `fleur.workflow`: Execution of static-DAG `Workflow` processes —
  models step dependencies as an ubergraph digraph (rejecting cycles) and runs
  them with a **dataflow scheduler**: each step is a future that starts once the
  steps it draws from are done, so independent steps and scatter jobs run
  concurrently (bounded by the executor); ExpressionTools and `when` guards
  evaluate in-process; a failure cancels in-flight tasks and is rethrown
  (fail fast). Wires each step's outputs into downstream inputs and
  the workflow outputs, inherits requirements/hints onto steps (process >
  step > workflow; requirements beat hints), and
  resolves each step's `run` (an inline process, or a CWL file reference —
  including the `file://` URIs cwljava produces — loaded via `fleur.preprocess`;
  an `http(s)://` URL is downloaded first via `fleur.remote`).
- `fleur.remote`: remote `run:` references (e.g. bio-cwl-tools tools by URL).
  `fetch!` downloads a URL once per run (keyed by session id) into
  `<workdir>/.fleur/remote/<hh>/<rest-of-sha256(url)>/<basename>` (atomic
  write; retries network errors/429/5xx, fails at once on other 4xx); when a
  download fails and an earlier copy exists it is used with a
  `remote-warning` (offline `--resume`). The copy is loaded by cwljava *as
  the URL* (`preprocess-file`'s `:uri`), so relative `run:`/`$import` inside
  it resolve remotely. Events: `remote-fetched` (debug), `remote-warning`.
  Only step `run:` refs; the top-level document must be a local file.
- `fleur.inputs`: builds the input object without a job file (see
  `docs/inputs.md`): flags named after the document's inputs, parsed by type
  (`parse-args` → `flag-values`; booleans `--x`/`--no-x`, arrays take several
  values/repeats/quoted globs, other types a YAML literal; `-`/`_`
  interchangeable; Fleur options after the document are passed back via
  `:fleur-args`); samplesheets for record/record-array inputs (`read-sheet`,
  `sheet-records`: CSV/TSV/JSON/JSONL/YAML, columns ↔ fields, cells by type,
  File paths relative to the sheet then the cwd, errors per line/column,
  collected and thrown as one `{:fleur/error :input}`); parallel arrays from
  one sheet (`sheet-columns`, `--sheet`/`--map`); file-pair discovery
  (`discover-records`, `'fq/*_R{1,2}.fq.gz'`); `help-text`, `template-yaml`,
  `sheet-header`; `build-job` puts it together (job file < sheet < flags).
- `fleur.main`: `cwl-runner`-style command-line entry point (`-main`,
  AOT-compiled into the uberjar). `split-args` takes Fleur options up to the
  document (tools.cli `:in-order`), then an optional job file, then input
  flags; it loads the document once (`fleur.process/load-document`), builds
  the job (`fleur.inputs/build-job`), checks required inputs, runs it
  (`run-loaded`) and writes the bound outputs as JSON (`emit-outputs!`).

The workflow involves:
1. Preprocessing CWL files with schema-salad-tool to resolve references and validate schema
2. Parsing the preprocessed CWL into Clojure data structures
3. Binding input values and default values to tool inputs
4. Building a task: command line, redirections, container spec, resources;
   writing its work dir (`.command.sh`/`.command.run`)
5. Submitting it to the executor (local: `ProcessBuilder` on virtual threads)
6. Binding outputs from the task's `out/`, and at the end of a top-level run
   publishing the final outputs into `--outdir`

## Development Commands

### Editor / AI tooling (clojure-mcp-light)
Optional CLI helpers for Clojure + AI assistants (nREPL eval, delimiter repair).
Not preinstalled in web/remote sessions — reinstall with:
```bash
bash scripts/setup-clojure-mcp-light.sh && export PATH="$PATH:$HOME/.local/bin"
```
See `docs/dev-setup/clojure-mcp-light.md` for details (including the proxy TLS
workaround needed for Babashka).

### REPL Development
```bash
# Start REPL with dev dependencies
clj -M:dev:nrepl

# Start REPL with Portal for data visualization
clj -M:dev -e "(require 'portal.api) (portal.api/start)"
```

### Building the CLI uberjar
The `fleur.main` namespace is a `cwl-runner`-style CLI. Build a standalone jar
with tools.build:
```bash
clojure -T:build uber      # -> target/cwl-runner-<version>-standalone.jar
```
Run it directly, or via the wrapper in `bin/cwl-runner` (put it on your PATH):
```bash
java -jar target/cwl-runner-<version>-standalone.jar <document.cwl> [<job.json|job.yml>]

ln -s "$(pwd)/bin/cwl-runner" ~/.local/bin/cwl-runner
cwl-runner resources/linear_math.cwl job.json > out.json   # the outputs as JSON
```
The document is preprocessed (cwljava by default) and run; the bound outputs
are written as a pretty-printed JSON object: to stdout when it is redirected
or piped (the cwl-runner convention; cwltest relies on it), to `outputs.json`
(in `--outdir`, else the current directory) when stdout is a terminal
(`bin/cwl-runner` exports `FLEUR_STDOUT_TTY=1`), or to `--outputs FILE`;
every successful run also keeps a copy in `.fleur/runs/<id>/outputs.json`. `bin/cwl-runner` finds the jar via
`$FLEUR_JAR` or the newest `target/cwl-runner-*-standalone.jar`. Options:
`--outputs FILE` (write the output object there), `--outdir DIR` (publish final outputs there; without it they stay in the work
dir), `-w/--workdir DIR` (task work dirs; default `$FLEUR_WORKDIR`, else
`./work`), `--resume [RUN]` (reuse unchanged tasks of the last run in the work
dir, or of RUN — a run name or session id; a bare `--resume` followed by an
existing file is treated as no-arg), `--cache {standard,deep}` (identify input
files by path+size+mtime, or by content), `--max-cores N`/`--max-ram MIB` (local executor budget; default the
machine), `--backend {cwljava,clojure,schema-salad-tool}`,
`--rerun RUN` (run RUN, a run name/id or `last`, again with its recorded
command line, resumed from it; must be started from the run's directory;
`rerun-args`), `--from STEP` (a step glob, repeatable: run it again even if
unchanged, i.e. `:fleur.engine/force`),
`--log-file PATH`, `--progress`/`--no-progress` (live view on/off; on by
default on a terminal), `-v/--verbose`, `-q/--quiet`,
`--help`, `-V/--version`. Inputs (`docs/inputs.md`): `--<input> value` flags
after the document (`cwl-runner doc.cwl --help` lists them), samplesheets /
file patterns for record-array inputs, `--sheet FILE --map COL=INPUT,...`,
`--make-template`, `--make-samplesheet INPUT`. Every run records its input
object as `<workdir>/.fleur/runs/<id>/inputs.json`. Run config (see `docs/config.md`, `docs/slurm.md`):
`-c/--config FILE` (repeatable), `-p/--profile a,b`, `--executor
{local,slurm}`, `--container-engine {docker,apptainer,singularity,none}`,
`--max-retries N`, `--no-config`, `--show-config`. The run header shows the
executor, container engine and profiles. The live view also shows SLURM job
counts (`jobs: N pending · M running`).

### HPC (SLURM + Apptainer) development
`scripts/dev-slurm.sh {install,start,stop,status}` sets up a single-node SLURM
23.11 in a dev container (munge, `proctrack/linuxproc`, `task/none`, no
cgroup.conf, `bf_interval=1`, `OverMemoryKill` so OOM kills can be tested; no
accounting, so `sacct` fails and Fleur falls back to `scontrol`). Apptainer
comes from `ppa:apptainer/ppa`. As root in a restricted container it needs
`root default capabilities = no` in `/etc/apptainer/apptainer.conf`;
unprivileged use needs `/dev/fuse` access (or `runOptions: --unsquash`).
`RUNNER_ARGS="--container-engine apptainer" scripts/conformance.sh --tags docker`
runs the conformance tests under apptainer.

Startup: `build.clj` AOT-compiles **every** namespace under `src/` (several are
loaded lazily via `requiring-resolve`, which would otherwise compile from
source at runtime), and `bin/cwl-runner` uses an auto-created AppCDS archive
(`<jar>.jsa`) — together ~3x faster CLI startup. Extra JVM flags:
`$FLEUR_JAVA_OPTS`. Namespaces resolved lazily must be loaded before any
concurrency starts (`fleur.engine/with-run` does this) — concurrent
`requiring-resolve` can return an unbound var.

`scripts/install.sh [DIR]` builds the jar and `target/fleur-tui` and links
`fleur`, `cwl-runner` and `fleur-tui` into `~/.local/bin` (or DIR). It replaces
links only, never a real file.

### The `fleur` command (`bin/fleur`)
The command the docs use: `fleur run|watch|runs|rerun|report|trace|inputs|version`.
A bash dispatcher with no logic beyond finding programs and printing help.
`watch`/`runs` exec `fleur-tui` (`-l` for `runs`; found beside the script, in
`target/`, or on the PATH), which starts at once; the others exec
`bin/cwl-runner --fleur-command=CMD args...`. `fleur.main/subcommand!` turns
those into `cwl-runner` command lines (`rerun-command`, `inputs-command`) or,
for `report` and `trace`, does them. The subcommand is an argument, not an environment
variable, so that a `cwl-runner` started inside a task does not inherit it; it
is not part of the recorded `:command-line`. `*command*` is the name used in
messages. `cwl-runner` keeps its own behaviour for other CWL tools and
cwltest. `fleur run|rerun --watch` execs `fleur-tui -start CMD args...`
(`tui/internal/fleur/start.go`): it starts `cwl-runner --fleur-command=CMD
--fleur-detached=FILE args...` in its own session (`setsid`), so the run
outlives the view and its terminal; the JVM names the run in FILE
(`*detached*`, `announce!`), and its output, quiet, goes to the run's
`run.log`, printed when the view closes after the run has ended. If the run
never starts, its output is printed and its exit status returned. In such a
view `ctrl+c` asks (cancel, or leave it running). Still to do: `fleur clean`.

### Run feedback / logging (`fleur.log`, Telemere)
Runs emit structured feedback through `fleur.log` (built on Telemere). Two
sinks:
- a **human-friendly view on stderr** — workflow/step/scatter lifecycle with
  durations (so the result JSON on **stdout** stays clean and pipeable); and
- an optional **detailed EDN log file** (`--log-file PATH`) carrying the full
  structured signals (argv, tool stderr, mounts, per-scatter-task progress, ...)
  at debug level.

The stderr view has two forms: a **live progress display** and a **plain
per-event line** view. The live view is a block redrawn in place (nothing
scrolls up behind it): a header (spinner, run name, steps done/total counted
as the TUI does, task counts, SLURM job counts, elapsed) and one row per step
laid out like the TUI's Steps pane (`step-rows`: a step of a scattered
sub-workflow is one row counting its runs, with aligned progress, elapsed,
running/waiting/failed/skipped/cancelled counts and the latest in-flight
task's tag, Nextflow-style). Columns don't jump: within a run their widths
only grow (`:widths`), the name column is sized from every step of the
started workflows (`workflow-start` carries `:steps`), the progress and
running/waiting columns are reserved, and the rare failed/skipped/cancelled
counts come after the tag. From 100 columns up, scattered steps also get a
segmented progress bar (`bar-parts`) and a reserved `~4m left` column
(`step-etas`: tasks left at the mean duration of the step's finished,
uncached tasks over those running now; the header shows the run's only once
every step in progress has one). Colours: 256-colour shades when `TERM`/
`COLORTERM` allow (`:color? :256`), else the basic 16. Rows beyond the terminal height collapse
(finished steps into one line, then `… n more`); lines are cut to its width.
Only the run's first line, warnings, task failures and the summary print
above it; retries and image pulls are counted/logged only. When the run
ends the final block stays on screen. It keeps no state of its own: it
renders the current run's `fleur.events` state (`step-rows` →
`render-live`, pure and unit-tested), so it must run as a synchronous
handler; a timer thread redraws between events (the clock, spinner).
The live view is **on by default when stderr is a terminal**: the JVM has no
cheap isatty check (`System/console` is nil whenever stdout is redirected),
so `bin/cwl-runner` checks `[ -t 2 ]` and exports `FLEUR_TTY=1` plus the
terminal size (`FLEUR_COLUMNS`/`FLEUR_LINES`, via `stty size`). Without it
(redirected stderr, plain `java -jar`, `TERM=dumb`) the plain lines are
used; `--progress` forces the live view, `--no-progress`, `-q` and `-v` use
the plain lines. `NO_COLOR` turns colour off. `progress-enabled?` in
`fleur.main` computes this.

`-v/--verbose` lowers the (plain) stderr view to debug (shows commands/scatter
detail); `-q/--quiet` limits it to warnings/errors. Tool exit codes are now checked:
a non-success exit (honoring `successCodes`) or a ToolTimeLimit time-out logs a
`tool-failed!` error and throws with the step, exit code, work dir and stderr
tail. Task start/finish (`task-start!`/`task-done!`, debug) carry the work dir.
Each top-level run logs `run <name> (session <id>)` at the start and a summary
`run <name> succeeded · N tasks executed, M cached` at the end; a cache hit
logs `↺ step (cached)` (`task-cached!`). Fleur is **quiet by
default** as a library — requiring it removes Telemere's default stdout handler;
call `fleur.log/init!` to enable sinks (the CLI does this automatically).
Tests capture signals directly via Telemere's `with-signals` (see
`fleur.log-test`).

### Testing
Tests use `clojure.test` and run via the Cognitect test-runner:
```bash
# Run the whole suite
clojure -X:test

# Run a single namespace
clojure -X:test :nses '[fleur.command-line-tool-test]'
```
Test files live in `test/`: `fleur.command-line-tool-test`,
`fleur.expression-test`, `fleur.expression-tool-test`, `fleur.preprocess-test`,
`fleur.process-test`, `fleur.workflow-test`, `fleur.runtime-test`,
`fleur.staging-test`, `fleur.docker-test`, `fleur.cwljava-test`,
`fleur.pipeline-test`, `fleur.log-test`, `fleur.validate-test`, `fleur.workdir-test`, `fleur.executor-test`
(local executor: admission, clamping, cancel, time limit), `fleur.task-test`
(hashing, work-dir layout, failure report, outdir publishing), `fleur.cache-test`
(`--resume`: hits/misses, partial workflow resume, scatter reorder, deep
hashing, output validation, failed tasks, concurrent runs, history), and
`fleur.benchmark-test`, `fleur.api-test` (handle, nav, provenance, timeline,
history, cancel), `fleur.server-test` (protocol over a real socket: hello,
subscribe backlog + live, snapshot, nav, read, errors, cancel, schema drift),
`fleur.rerun-test` (fail → fix → rerun, `:from`, `retry!`,
input overrides, past-run rerun, task lookup), `fleur.remote-test` (remote
`run:` over a local HTTP server: relative refs, cache, offline fallback,
retries, 404; default input formats), `fleur.events-test` (reducer, JSON round trip, replay = live state,
failed/resumed/concurrent runs), `fleur.inputs-test` (flags, samplesheets, discovery,
templates, and a samplesheet-driven run recording `inputs.json`);
`fleur.workflow-test` also covers scheduler concurrency
and fail-fast; `fleur.config-test` (parsing, validation messages, merging,
profiles, step globs, retry policy, end-to-end retry with memory escalation),
`fleur.apptainer-test` (naming, concurrent SIF pulls with a fake binary,
exec argv; a real-apptainer run, guarded) and `fleur.slurm-test` (the SLURM
executor against fake sbatch/squeue/sacct/scontrol/scancel: completion,
kills without `.exitcode`, accounting fallbacks, the wrapper time guard, NFS
lag, cancel, queue size, rate limit, flaky commands, a scatter workflow with
an OOM retry). All should
stay green. `fleur.cwljava-test` exercises the default `:cwljava` backend and
runs as part of the normal suite (cwljava is a regular dependency).

`fleur.docker-test`'s end-to-end container test is guarded: it runs only when a
Docker daemon is reachable and the `busybox:latest` image is already present,
and otherwise skips (so the suite passes without Docker). To exercise it, start
a daemon and pull the image first:
```bash
dockerd >/tmp/dockerd.log 2>&1 &   # if no daemon is running
docker pull busybox:latest
```

### Documentation site
`docs/` is the user documentation, built into a site with Zensical (pinned in
`requirements-docs.txt`; it reads `mkdocs.yml`, whose `nav` lists the pages).
Preview: `uv run --no-project --with-requirements requirements-docs.txt
zensical serve`; check: `zensical build --strict` (broken links fail; CI does
this in `.github/workflows/docs.yml`, which also publishes `main` to GitHub
Pages). `ROADMAP.md`, `cwl-v1.2/` and `dev-setup/` are excluded. Update the
pages with the behaviour they describe: a new CLI option goes in
`docs/cli.md`. The screenshots `docs/assets/tui-{dark,light}.png` come from
`tui/cmd/snapshot`. Links to files outside `docs/` must be full GitHub URLs.

### Releases
The version lives in `resources/fleur/version.txt` (read by `fleur.main`,
`build.clj` and the scripts). `scripts/package.sh` builds
`dist/fleur-linux-{amd64,arm64}.tar.gz` (`fleur`, runner, jar, static `fleur-tui`, the
demo, licences) and `SHA256SUMS`; `scripts/smoke-release.sh ARCHIVE` installs
one read-only in a temp dir and runs the demo. `.github/workflows/release.yml`
does both, plus the tests, when a `v<version>` tag is pushed, and publishes a
GitHub release; on PRs touching the packaging it only builds and smoke-tests.
To release: set the version, merge, then `git tag v0.2.0 && git push origin
v0.2.0`. Archive names carry no version: `docs/install.md` links to
`releases/latest/download/`.

### CWL conformance suite
`scripts/conformance.sh` runs the official CWL v1.2 conformance tests (via
`cwltest`, `pip install cwltest`) against the uberjar and prints a per-tag pass
table, the most common failure messages, and a diff (newly passing /
regressions) against the committed baseline `conformance/passing.txt`. See
`docs/ROADMAP.md` for the plan, scoreboard and working rules.

### Cockpit TUI (`tui/`)
A separate Go module (`github.com/fleur-cwl/fleur/tui`, Go 1.27, Bubble Tea
v2 / Lip Gloss v2 from `charm.land/...`): `internal/fleur` (run discovery
from `.fleur/runs/*/events.jsonl` + `control.json`, socket client with an
unbounded event queue), `internal/state` (a Go mirror of the parts of
`fleur.events/apply-event` it shows), `internal/ui` (the model). Live runs go
through the control socket; finished runs are replayed. `r`/`R` rerun a
finished run (from the selected task's step): the TUI starts a detached
`cwl-runner --rerun` in the run's `:cwd` (`run-start` carries `:cwd` and
`:rerunnable`) and switches to the new run (`internal/fleur/rerun.go`).
`o` is the run picker (`internal/ui/picker.go`: runs newest first, reruns
indented under the run they resumed; status/counts from each run's last
`run-summary`). The Steps pane lists steps not started yet, dimmed, from
`workflow-start`'s `:steps`. Colours live in `internal/ui/theme.go` (dark and
light palettes, picked from the terminal's background; reverse-video
selection below 256 colours), as do the panes' titled borders (`pane`) and
progress bars (`bar`). `rowPadding` varies the blank next to the borders by
row so Bubble Tea never uses scroll regions, which Windows Terminal botches.
Estimates are `internal/state/eta.go`, the same
calculation as `fleur.log/step-etas`: change both together. `cd tui && go test
./... && go build -o fleur-tui .` (Go is installed in `~/.local/go`). See
`tui/README.md`.

### Example workflows and test data
`workflows/` holds runnable examples: `gene-detection/` (BLAST, scatter),
`variant-calling/` (bwa/samtools/bcftools, one sample), `read-qc/` (host
python only; scatter over sample records, `cwl.output.json`; also a benchmark
case) and `multi-sample-variant-calling/` (index once, per-sample
sub-workflow scattered over records, joint calling, truth scoring), and
`remote-variant-calling/` (every step a bio-cwl-tools tool referenced by URL
at a pinned commit: fastp, bwa-mem2, samtools, lofreq, multiqc; paired
samples only, as fastp.cwl fails on a null `fastq2`; `fleur.yml` scales the
tools' resource hints down). `demo/`
is a pipeline-shaped workflow of fake host-`python3` tools for watching runs
(TUI, the live progress view) and the fix-and-rerun loop (a TUI proving ground:
nested scatter over samples then regions, `when`-skipped steps, `pickValue`,
parallel branches, gathers): `--n` samples, durations in
`[min_secs, max_secs]`, `fail_rate` (deterministic per-sample failures, only
in the failing task's argv, so `--resume` reruns just those) and
`flaky_rate` (random exit 75, retried via `demo/fleur.yml`).
`workflows/test-data/short-reads/` is a deterministic synthetic dataset
(`generate_data.py`): a 10 kb reference, four samples (one single-end, one
failing QC) with planted SNPs in `truth.tsv`, and samplesheets. The
containerized examples need Docker or `--container-engine apptainer`.

### Benchmark corpus
`benchmark/` holds a growing set of semi-realistic CWL tools/workflows used as a
development benchmark, driven by `fleur.benchmark-test` from
`benchmark/manifest.edn`. Each case is `:supported` (must match its `:expected`
output — a regression guard) or `:unsupported` (exercises a not-yet-implemented
CWL feature; `:expected` is the correct spec output and the test asserts Fleur
does **not** match yet, so the suite stays green until the feature lands and then
turns red — the cue to promote the case). This makes the manifest an executable
roadmap; the initial batch targets the known gaps (scatter, conditional `when`,
`linkMerge`, `loadContents`). See `benchmark/README.md` (incl. how to add a case).

## Dependencies

- **schema-salad**: External tool required for CWL preprocessing (installed via conda)
- **Docker**: Required for executing tools with Docker requirements
- **Core Clojure libraries**: data.json for JSON parsing, clj-yaml for YAML support
- **Rhino** (`org.mozilla/rhino`): pure-Java ECMAScript engine used by
  `fleur.expression` to evaluate CWL JavaScript expressions on the JVM
- **ubergraph** (`ubergraph/ubergraph`): directed-graph library used by
  `fleur.workflow` for step-dependency ordering, cycle detection, and (optional)
  visualization
- **cwljava** (`com.github.common-workflow-language/cwljava`): the
  schema-salad-generated CWL Java SDK (`org.commonwl.cwlsdk.cwl1_2`), pulled from
  GitHub via JitPack (`:mvn/repos`). Powers the default `:cwljava` preprocessing
  backend. Loaded reflectively, so it stays a runtime/classpath dependency with
  no compile-time coupling.
- **Malli** (`metosin/malli`): schemas for the run control protocol
  (`fleur.protocol`): request validation and the generated JSON Schema.
- **Telemere** (`com.taoensso/telemere`): structured logging/telemetry, wrapped
  by `fleur.log` to drive run feedback — a minimal human view on stderr and a
  detailed EDN log file (see the "Run feedback / logging" section above).

## Key Data Structures

CWL tools are represented as Clojure maps with the structure:
- `:baseCommand`: The base command to execute
- `:inputs`: Map of input specifications with binding information
- `:outputs`: Output specifications (binding logic not yet implemented)
- `:requirements`/`:hints`: Docker and other execution requirements

Input processing follows this pipeline:
1. Associate provided values with inputs
2. Apply default values where specified
3. Sort inputs by position from inputBinding
4. Format values based on type (string, File, Directory)
5. Build final command line

## Development Environment

The `dev/user.clj` namespace contains:
- Sample CWL tools and job definitions for testing
- Templates for common CWL constructs
- Portal integration for data inspection
- Helper functions for REPL-driven development

Use the dev namespace examples like `hello-world-tool` and `javac-tool` to understand the expected data structures and test functionality interactively.

## CWL Specification Reference

The authoritative CWL v1.2 spec lives at <https://www.commonwl.org/v1.2/>. The
most relevant pages:
- **CommandLineTool**: <https://www.commonwl.org/v1.2/CommandLineTool.html> —
  what Fleur implements today.
- **Workflow**: <https://www.commonwl.org/v1.2/Workflow.html> — Phase 4 target.
- **User guide**: <https://www.commonwl.org/user_guide/> — worked examples.

A copy of the source schema (SALAD `.yml`) and prose is vendored under
`docs/cwl-v1.2/` (`CommandLineTool.yml`, `Workflow.yml`, `Process.yml`,
`Operation.yml`, `concepts.md`, `invocation.md`). These `.yml` files are the
normative field definitions — consult them when unsure about a field's meaning
or defaults.

### Process types
Every CWL document has a `class`. The four process types are `CommandLineTool`,
`ExpressionTool`, `Workflow`, and `Operation`. Fleur handles `CommandLineTool`,
`ExpressionTool`, and static-DAG `Workflow` processes with scatter/gather,
conditional `when`, multi-source `linkMerge` and `pickValue` (all dispatched via
`fleur.process/run`); `Operation` is not yet implemented. Input type shorthands (e.g. `n: int`, `int?`,
`File[]`) are expanded by `fleur.preprocess/preprocess`, but `run` does not apply
it automatically yet — preprocess the document first, or write inputs in full
form (`n: {type: int}`).

### Command-line building algorithm (CommandLineTool §4.1)
This is the algorithm `build-command-line` implements (a port of cwltool's
`bind_input`/`generate_arg`, which is the tie-breaker for spec ambiguities):
1. Collect `CommandLineBinding` objects from `arguments`; sort key `[position, i]`
   where `i` is the index in the `arguments` list (`position` may be an
   expression; null means 0).
2. Collect bindings from `inputs` (recursively for record/array/union types);
   sort key is `[position, name]`, with nested bindings (array items, record
   fields) prefixed by their parent's key. A union binds against the first
   member the value matches; an array schema's own `inputBinding` applies to
   each item; `Any` is bound by the value's shape. Null inputs bind nothing
   (even with `valueFrom`).
3. Sort keys compare element-wise like cwltool: a shorter key first on a
   common prefix, and an int/string pair compared as strings.
4. `baseCommand` entries are bindings at position `[-1000000, i]`.
5. Render each binding to tokens using the rules below.
6. Under `ShellCommandRequirement`, tokens are shell-quoted (unless the
   binding has `shellQuote: false`), joined with spaces, and the command line
   becomes `["/bin/sh" "-c" script]`.

### CommandLineBinding fields
- `position` (default `0`): the primary sort key.
- `prefix`: a flag string added before the value.
- `separate` (default `true`): if true, `prefix` and value are separate argv
  entries; if false they are concatenated into one.
- `itemSeparator`: for arrays, join elements into one string with this separator.
- `valueFrom`: a constant or expression that replaces/derives the value.
- `shellQuote` (default `true`): only meaningful under `ShellCommandRequirement`.

### Type → argument rules
- **null**: add nothing.
- **boolean**: if true add `prefix`; if false add nothing.
- **string / number**: add `prefix` and the (decimal) value; floats never use
  scientific notation.
- **File / Directory**: add `prefix` and the value of `.path`.
- **array**: with `itemSeparator`, add `prefix` + joined string; otherwise add
  `prefix` then recurse into each element; an empty array adds nothing.
- **record/object**: the record's own binding adds just its `prefix`; fields
  with an `inputBinding` are bound recursively by their positions.

### Runtime notes
- Values referenced as `$(...)` / `${...}` are **parameter references /
  expressions** (`runtime.*`, `inputs.*`, etc.). `fleur.expression` evaluates
  them: parameter references always, and full JavaScript when the tool declares
  `InlineJavascriptRequirement`. `build-command-line`'s 2-arity form takes an
  `evaluation-context` (see `fleur.command-line-tool/evaluation-context`) and
  resolves `arguments`/`valueFrom`; the 1-arity form still emits them literally.
  `execute` and `bind-outputs` are likewise context-aware, evaluating
  `stdin`/`stdout`/`stderr` and output `glob`/`secondaryFiles`/`format`.
- The `runtime` object is populated by `fleur.runtime/make-runtime`; for a task
  its outdir/tmpdir are the work dir's `out/`/`tmp/` (cores/ram/outdirSize/
  tmpdirSize come from `ResourceRequirement` — `<x>Min`, else `<x>Max`, which
  may be expressions over the bound inputs, rounded up — or defaults).
  `command-line-tool/run` ties the
  whole pipeline together: `prepare` (defaults -> job values -> resolve input
  paths -> loadContents) -> `fleur.task/build` (hash -> work dir -> runtime ->
  input secondaryFiles/listings -> (optional stage-inputs) ->
  InitialWorkDirRequirement (inputs re-pointed at staged copies) -> context ->
  command line -> scripts; HOME/TMPDIR set to runtime.outdir/tmpdir) ->
  executor -> exit check -> bind-outputs. `execute` (in-JVM
  `clojure.java.shell`) remains for unit tests but is no longer on the run path.
- Work dir default: the CLI uses `--workdir`/`$FLEUR_WORKDIR`/`./work`; the
  library (`fleur.process/run` etc.) uses `:workdir`, else `$FLEUR_WORKDIR`,
  else a fresh temp dir. `:outdir` (CLI `--outdir`) publishes the final outputs
  there at the end of a top-level run; nested runs never publish.
- Input Files are resolved to absolute paths (`fleur.staging/resolve-inputs`),
  so tools run in `runtime.outdir` still find their inputs. Following cwltool,
  path resolution uses two bases: `:job-basedir` for relative paths in the
  provided-inputs/job values, and `:basedir` (the document base) for `run:`
  refs, `$import`, and `File` `default:` values. The CLI derives them from the
  file arguments (job paths relative to the job file, document refs relative to
  the document), so a run works from any working directory; the library API
  defaults both to the current working directory (pass `:job-basedir`/`:basedir`
  to override). `run`'s `:stage-inputs?` copies inputs into the working dir;
  `InitialWorkDirRequirement` entries are always staged there.
- **Outputs** (`bind-outputs`, a port of cwltool's `collect_output`): a
  `cwl.output.json` written by the tool is the output object; otherwise globs
  (Python-glob semantics, sorted) yield File/Directory objects with
  `location`/`basename`/`nameroot`/`nameext`/`size`/`checksum`;
  `loadContents`, `loadListing`, `outputEval` (with `runtime.exitCode`),
  `secondaryFiles`, `format`, single-File unwrapping, optional nulls and
  record-typed outputs follow cwltool. The CLI completes the final object
  (`fleur.staging/finalize-output`) and drops File `contents`, as cwltool does.
- **Inputs**: input `secondaryFiles` are discovered next to the primary File
  (required ones must exist) for top-level processes; inside a workflow
  (`:fleur/nested?` opt) only a File's own `secondaryFiles` listing counts.
  Job `format` values using the document's `$namespaces` prefixes are expanded.
  An explicit `null` for an input with a `default` keeps the default. The
  `type: stdin` input shorthand becomes a File read as the tool's stdin.
- **ExpressionTool** results that are File/Directory literals (`contents` /
  `listing` without a location) are written into the outdir.
- **InitialWorkDirRequirement** follows CWL v1.2/cwltool (expressions yielding
  Files/Dirents/arrays/null, JSON-serialized non-string entries, entrynames in
  subdirectories); entries are copied, and input Files staged this way are
  re-pointed at the staged copy (`stg/remap-paths`; under a container at the
  copy's in-container path, `staged-container-paths` in `fleur.task`, so e.g.
  `bwa-mem2 index $(inputs.sequences)` writes next to the staged copy).
- **Default formats** (`fleur.process/default-formats`, in `run-loaded`): a
  top-level input File with no `format` gets the single format its input
  parameter or record field declares (cwltool would reject it); bio-cwl-tools
  tools rely on `$(inputs.x.format)`.
- **Done**: `loadContents` on File inputs (top-level or `inputBinding`, first
  64 KiB) and on output `outputBinding` (incl. `outputEval`); `EnvVarRequirement`
  (exported by `.command.run` locally, `docker run --env` in a container);
  stdout/stderr stream straight to files (shell redirection in `.command.run`);
  ToolTimeLimit (numeric/expression `timelimit`); `ShellCommandRequirement`;
  `InlineJavascriptRequirement.expressionLib`.
- **Validation** (`fleur.validate`): before anything runs, the bound inputs
  of every CommandLineTool/ExpressionTool/Workflow are checked against their
  declared types (messages name the parameter path, expected type and value,
  e.g. `input rec.f2[1]: expected File, got Directory /x`) and File `format`s
  (incl. record fields/array items; lenient when the file has no format or
  the document loads `$schemas` ontologies); CommandLineTool outputs are
  type-checked after collection (ExpressionTool outputs are not, as in
  cwltool); `ToolTimeLimit.timelimit` must be non-negative; `run-file` rejects
  v1.2/v1.1 features in documents declaring an older `cwlVersion`
  (`check-versions!`, recursing into `run:` refs). Errors carry
  `{:fleur/error :validation}`. Before validation, `normalize-inputs` (and
  the workflow's env seeding) sets absent optional record fields to null
  (`fleur.types/fill-record-nulls`), as cwltool does, so `$(self.r2)` on a
  single-end sample record is null rather than a missing-key error.
- **Parameter references are strict** (cwltool): an unknown root, a missing
  field, a field of null/a non-object, or an out-of-range index is an error;
  under InlineJavascriptRequirement expressions go to JavaScript, where a
  missing field is `undefined`. Workflow steps pass the run process only its
  declared inputs (other step inputs are visible to `valueFrom`/`when` only).
- **Staging**: an explicit File/Directory `basename` is kept by
  `resolve-file`. An input that is renamed, or whose secondaryFiles are not
  siblings named by their basenames, is staged (`stage-renamed-inputs!`) as
  symlinks under `<task>/in/<n>/` with its secondaryFiles beside it; other
  inputs are used in place. Under Docker, inputs are mounted by basename.
- **InplaceUpdateRequirement**: `writable` IWD entries are symlinked to the
  original instead of copied (under Docker the original is also bind-mounted
  read-write at its own path). Absolute IWD entrynames are allowed only when
  DockerRequirement is a requirement: staged under `<task>/iwd/` and mounted
  at that path. Docker mounts use `--mount type=bind,...` (paths with `:`).
- **Not yet done**: symlink-vs-copy policy tuning; ontology reasoning for
  `format` (subclass/equivalent).
- Preprocessing (`$import`/`$include`, `$graph`, identifier and type-name
  resolution) is defined by schema-salad. `fleur.preprocess` provides a
  backend-swappable API: the native `:clojure` backend currently does type-DSL
  expansion + inputs/outputs normalization (and errors on `$import`/`$graph`),
  while `:schema-salad-tool` shells out for full fidelity. Preprocessing is not
  yet applied automatically by `run` — call `fleur.preprocess/preprocess[-file]`
  before running a document that uses these features.

## Suggested Implementation Roadmap

### Phase 1: Core CommandLineTool Fixes
- ✅ Complete `bind-outputs` function with glob pattern matching
- ✅ Command-line building rewritten to follow the CWL algorithm: vector
  `baseCommand` splicing, `arguments`, position sorting, and the
  `prefix`/`separate`/`itemSeparator` CommandLineBinding rules plus per-type
  formatting (string, number, boolean, File, Directory, array, null). The old
  `format-input-value` was replaced by `binding-tokens`.
- ✅ Evaluate CWL parameter references / expressions (`$(runtime.outdir)`,
  `$(inputs.x)`, `${ ... }`) via `fleur.expression` (pure-Clojure parameter
  references + Rhino JavaScript under `InlineJavascriptRequirement`), wired into
  `build-command-line` (`arguments`/`valueFrom`), `execute`
  (`stdin`/`stdout`/`stderr`), and `bind-outputs` (`glob`/`secondaryFiles`/`format`).
- ✅ Populate the `runtime.*` object automatically (`fleur.runtime/make-runtime`).
- ✅ `stdin`/`stdout`/`stderr` redirection (in `execute`), and the `stdout`/
  `stderr` output *type* shorthands (`expand-std-stream-outputs`).
- ✅ Output file collection incl. `secondaryFiles` (suffix/`^` and expression
  patterns), `format`, `loadContents`, and `outputEval` (scalar/array outputs
  derived from globbed Files). Still to do: output validation.
- ✅ Resolve input File paths to absolute + populate File metadata, stage inputs
  into the working directory, and process `InitialWorkDirRequirement`
  (`fleur.staging`). The `tar_extract` sample now runs end-to-end.
- Add proper error handling throughout execution pipeline

### Phase 2: Docker Integration  
- ✅ Process `DockerRequirement` in `run`: resolve/pull the image, mount inputs
  read-only and the outdir/tmpdir read-write, remap input paths to their
  container locations, run the command via `docker run -w <container outdir>`,
  and collect outputs from the host outdir (`fleur.docker`). Verified end-to-end
  against `busybox`.
- ✅ Run the container as the invoking user (`--user <uid:gid>`, default on; see
  `run`'s `:match-user?`/`:docker-user`) so outputs aren't root-owned.
- ✅ Honor the CWL `NetworkAccess` requirement: `docker run --network none`
  unless `networkAccess` is enabled (`fleur.docker/network-arg`).
- Still to do: `dockerFile`/`dockerLoad`/`dockerImport` image sources, and
  `--gpus`/other resource controls.

### Phase 3: Schema Validation & Testing
- ✅ Set up test framework (`clojure.test` via Cognitect test-runner, `:test` alias)
- ✅ Backend-swappable preprocessing API (`fleur.preprocess`). The default
  `:cwljava` backend (schema-salad-generated Java SDK via JitPack) does
  full-fidelity loading, adapted back into Fleur maps; a native `:clojure`
  subset and a `:schema-salad-tool` shell remain available.
- ✅ Preprocessing wired into execution via `fleur.process/run-file`, which
  preprocesses a CWL file (cwljava by default; resolved workflow refs shortened
  back to Fleur's `stepid/outputid` form) and runs it. The map-based `run`
  stays a plain executor of an already-normalized process. Still to do:
  optionally revisit cwljava sourcing (JitPack vs. build-and-host/vendor) and
  grow the native subset as a dependency-light fallback.
- Add clojure.spec or schema validation for CWL documents
- Add integration tests that execute real CWL files end-to-end
- Validate against CWL conformance tests

### Phase 4: Workflow Support
- ✅ `ExpressionTool` process class (`fleur.expression-tool`) and a class
  dispatcher (`fleur.process/run`) covering CommandLineTool + ExpressionTool.
- ✅ `Workflow` class parsing (steps, `in`/`out`, `outputSource`; map & list
  forms) and step dependency resolution — topological order via an ubergraph
  digraph with cycle detection, output→input wiring, step `default`/`valueFrom`,
  requirement inheritance, sub-workflow recursion, and multi-file `run:`
  references (`fleur.workflow`). Example pipeline:
  `workflows/variant-calling/` (bwa + samtools + bcftools).
- ✅ Scatter/gather (`fleur.workflow`): single-input scatter and multi-input
  `scatterMethod` (`dotproduct`, `flat_crossproduct`, `nested_crossproduct`),
  gathering step outputs into (nested) arrays; an empty scatter input yields
  empty outputs, and per-element `valueFrom` on a scattered input (evaluated per
  job with `self` bound to the element).
- ✅ Conditional step execution (`when`, `fleur.workflow`): the guard is
  evaluated with `inputs` bound to the step's input object (and per job for a
  scattered step); a skipped step produces null for every output. A non-boolean
  guard is a fatal error.
- ✅ Multi-source inputs (`linkMerge`): `merge_nested` (one entry per source, the
  default) and `merge_flattened` (concatenate, flattening array sources one
  level), on both step inputs and workflow output `outputSource`. Input
  type-shorthand normalization lives in `fleur.preprocess`. A single-item
  source list without `linkMerge` is not wrapped.
- ✅ `pickValue` (`first_non_null`, `the_only_non_null`, `all_non_null`) on
  step inputs and workflow outputs, after `linkMerge` (`fleur.workflow/pick-value`).
- ✅ Workflow-level `loadContents` (workflow inputs and step inputs), step-level
  `requirements`/`hints`, and `cwl:requirements` in the input object
  (`fleur.process/apply-job-requirements`, highest precedence).
- ✅ Inline sub-workflow source refs are resolved per scope in
  `fleur.preprocess` (`resolve-workflow-refs`), so nested step ids that repeat
  an enclosing step's id don't collide.
- Remaining Workflow gaps: `Operation` process class; full workflow output
  type validation (only an array-into-non-array check exists).
