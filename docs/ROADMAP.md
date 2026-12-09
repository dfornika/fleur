# Fleur roadmap: a robust, user-friendly CWL engine

Goal: a "Nextflow for CWL". It should be a spec-complete CWL v1.2 runner with a
real execution engine: concurrent dataflow scheduling, pluggable executors
(local → **SLURM** → AWS Batch), pluggable container runtimes (Docker →
**Apptainer**), `--resume` via task caching, and good run feedback (progress,
trace/report, actionable errors).

Fleur is implemented against the spec, measured by the official conformance
suite. This file is the shared brief for the people and agents working on it.
Keep it current: tick items off and update the scoreboard as work lands.

## Ground rules (for every work package)

- **Spec first.** The normative definitions live in `docs/cwl-v1.2/*.yml`; the
  prose spec is at <https://www.commonwl.org/v1.2/>. When behaviour is
  ambiguous, cwltool (the reference runner) is the tie-breaker.
- **Measure with the conformance suite.** `scripts/conformance.sh` (needs
  `pip install cwltest`) builds the uberjar, runs the CWL v1.2 suite, and prints
  a per-tag pass table, the most common failure messages, and a diff against
  the committed baseline `conformance/passing.txt` (newly passing tests and
  **regressions**). Useful variants:
  - `BUILD=0 scripts/conformance.sh -n 1-30`: a subset, without a rebuild.
  - `scripts/conformance.sh --tags shell_command`: one tag.
  - Run a single test by hand: `cd .conformance/cwl-v1.2 && ../../bin/cwl-runner
    --outdir /tmp/o tests/<tool>.cwl tests/<job>.json`.
  
  A work package must not regress passing tests. When it's done, promote the
  baseline: `cp target/conformance/passing.txt conformance/passing.txt`.
- **Unit tests stay green**: `clojure -X:test`. Add tests for new behaviour.
- **Docker** tests need a daemon (`dockerd >/tmp/dockerd.log 2>&1 &`). Docker
  Hub may answer 429 (rate limit); retry.
- Keep `CLAUDE.md` accurate when architecture changes.
- Commit in small, well-described steps.

## Scoreboard

| date       | all          | required | command_line_tool | workflow | notes            |
|------------|--------------|----------|-------------------|----------|------------------|
| 2026-12-04 | 84/378 (22%)  | —        | —                 | —        | Phase 0 baseline (corrected: the first harness over-counted 26 phantom passes from junit.xml) |
| 2026-12-04 | 303/378 (80%) | 76/84    | 173/195           | 122/173  | WP-ENGINE + WP-CLT-1 |
| 2026-12-04 | 350/378 (92%) | 76/84    | 176/195           | 166/173  | + WP-RESUME, WP-WF-1; full suite now ~6 min (was ~12) |
| 2026-12-04 | 377/378 (99.7%) | 84/84 | 194/195          | 173/173  | + WP-CONF-TAIL; only `networkaccess` fails (sandbox proxy TLS) |
| 2026-12-05 | 378/378 (100%) | 84/84 | 195/195          | 173/173  | run locally with Docker: `networkaccess` passes (it only failed behind the sandbox proxy) |

## Phase 0: Measure ✅
- ✅ `scripts/conformance.sh` + committed baseline `conformance/passing.txt`.

## Phase 1: Engine core

Today a run happens in-process and sequentially: `workflow/run` topologically
sorts the steps and calls `process/run` for each one, and
`command-line-tool/run` shells out with `clojure.java.shell`. Phase 1 turns this
into a real engine. Everything later (SLURM, Apptainer, resume, reports) builds
on these seams.

### 1a. Task + work directory + executor seam (WP-ENGINE) ✅
- **Task**: a fully resolved CommandLineTool invocation as plain data: id/label,
  `:hash`, the argv (or shell script under ShellCommandRequirement), env,
  stdin/stdout/stderr, staged inputs/InitialWorkDir entries, container spec,
  resources (`cores`, `ram`, `outdirMin`, `tmpdirMin`, time limit),
  `successCodes`. Building a task is separate from running it.
- **Work directory**, Nextflow style: `<workdir>/<hh>/<rest-of-hash>/` holding
  - `.command.sh`: the tool's command line,
  - `.command.run`: a self-contained bash wrapper that sets up the env,
    stdin/stdout/stderr redirection and the container invocation, runs
    `.command.sh`, and writes `.exitcode`,
  - `.command.out` / `.command.err` / `.exitcode` / `.task.edn`,
  - `out/` (= `runtime.outdir`, the tool's cwd) and `tmp/` (= `runtime.tmpdir`).
  
  Executing a generated wrapper script, not argv from the JVM, keeps local,
  SLURM and Batch uniform: every executor just runs `.command.run` somewhere.
  The workdir is `--workdir DIR` (env `FLEUR_WORKDIR`, default `./work`). On
  completion, the final workflow outputs are copied/linked into `--outdir`
  (cwltool semantics), and the output JSON references them there.
- **Executor protocol** (`fleur.executor`): `(submit! ex task) →
  CompletableFuture<result>` (result = exit code + timings), `(cancel! ex
  task-id)`, `(shutdown! ex)`. Each executor owns its own queueing/throttling.
  A `local` executor runs `.command.run` with `ProcessBuilder` on **virtual
  threads**, admitting tasks against a cores/RAM budget (default: the machine).
- **Container runtime protocol** (`fleur.container`): it contributes the
  container prefix/mounts/user/network to `.command.run`. Move the existing
  `fleur.docker` logic behind it; `apptainer` comes in Phase 3.
- Output collection (`bind-outputs`) reads from the task's `out/`.
- Done: `fleur.task` (build vs run; `:cache-key` = content hash, work-dir
  `:hash` = cache-key + session id + task path), `fleur.workdir`,
  `fleur.executor` + `fleur.executor.local` (virtual threads, cores/RAM
  admission, clamping, cancel, ToolTimeLimit), `fleur.container` (`:docker`
  engine; mounts as data), `fleur.engine` (`with-run`, `publish-outputs`).
  `.command.sh` is what runs locally; under a container `.command.run` puts the
  tool argv directly after the container prefix (no shell needed in the image).

### 1b. Dataflow scheduler (WP-ENGINE) ✅
- Replace the sequential topological loop with a dataflow scheduler: a step
  becomes ready once all its sources are available, and ready steps and scatter
  jobs run concurrently (bounded by the executor). ExpressionTools and `when`
  guards evaluate in-process. Sub-workflows nest naturally.
- Fail fast: on a task failure, cancel in-flight tasks and report the failure
  (later: `--keep-going`).
- Lifecycle events go through `fleur.log` (the progress display must cope with
  several running steps at once).
- Done: step futures on virtual threads (`fleur.engine/after`), scatter jobs
  concurrent, fail fast via the run's in-flight set; progress shows one live
  line per running step.

### 1c. Caching and `--resume` (WP-RESUME, after 1a/1b) ✅
- Task hash = hash of (canonical tool doc, input values with file identity
  (path + size + mtime by default; `--cache=deep` hashes contents), container
  image, relevant env/requirements).
- On `--resume`, a task whose work dir holds a success `.exitcode` and recorded
  outputs (`.outputs.json`) is reused, not rerun. Log cache hits distinctly.
- Done: `fleur.cache` + `fleur.history`. The cache key (`fleur.task/resolved-key`)
  covers the tool doc, input identities, image, resolved argv/env/stdio,
  container spec, staged IWD content, success codes, cache mode and format
  version. Successful tasks record `.outputs.edn` (EDN, with output-file
  size/mtime) and are indexed per run under
  `<workdir>/.fleur/runs/<run-id>/cache/` (index lookup, not session replay:
  robust to scatter reordering); a hit needs a success `.exitcode` and intact
  outputs. Runs are recorded in `runs/<run-id>/run.edn` with generated names.
  CLI `--resume [RUN]`, `--cache {standard,deep}`; library `:resume`/`:cache`.
  Hits log `↺ step (cached)`; the run summary counts executed vs cached.

## Phase 2: Conformance push (parallel WPs by area)
Driven by `target/conformance/errors.txt` and the per-tag table. Rough groups:
- **WP-CLT**: command-line tool semantics: type handling crashes,
  ShellCommandRequirement, EnvVar under Docker, input validation/type checking,
  secondaryFiles on inputs, SchemaDefRequirement, `loadListing`,
  InplaceUpdate, resource requirements, output validation, IWD edge cases.
- **WP-WF**: workflow semantics: `pickValue`, `Operation`, scatter/valueFrom
  edge cases, `MultipleInputFeatureRequirement` corners, sub-workflows.
- **WP-EXPR**: expressions and loading: `expressionLib`, `$include`, JS
  function-body expressions, format checking, mixed versions.

Target: all `required` tests, then everything except features we choose to
skip deliberately (each such skip documented).

Notes from WP-CLT-1 (110 -> 329/378; required 83/84):
- Done: cwltool-style binding/command line (`bind_input`/`generate_arg`),
  ShellCommandRequirement, output collection (`collect_output`: location,
  size, checksum, Directory listings, cwl.output.json, records), `fleur.types`
  for compound/union/SchemaDef types, cwl-utils interpolation port, input
  secondaryFiles/loadListing, IWD per v1.2, HOME/TMPDIR, ResourceRequirement
  rounding/expressions, cwljava `$graph`/big ints, ExpressionTool literals.
- Left for CLT: InplaceUpdate (needs writable/symlinked inputs), staging inputs
  under their `basename` with secondaryFiles alongside (dir4-style, IWD
  passthrough with renamed basename), absolute IWD entrynames under Docker,
  `--mount` for paths containing colons, networkaccess (docker network),
  EnvVarRequirement/requirements in the input object (`cwl:requirements`).
- Left for WF: `pickValue` (~20), embedded subworkflow ids treated as a cycle
  (5), workflow-level loadContents (3), step requirement overrides,
  per-step output name collisions when publishing.

Notes from WP-WF-1 (303 -> 350/378; workflow 166/173, conditional 46/46,
multiple_input 35/35, scatter 42/42, subworkflow 17/17, step_input 20/20,
input_object_requirements 3/3, multiple 4/4):
- Done: `pickValue` on step inputs and workflow outputs (after `linkMerge`,
  with the required failures); single-item source lists not wrapped; a minimal
  workflow-output check (array into a non-array type fails); inline
  sub-workflow sources resolved per scope in `fleur.preprocess`
  (`resolve-workflow-refs`), fixing the spurious "cycle" for nested steps that
  reuse an enclosing step id; workflow/step-input `loadContents`;
  `nested_crossproduct` with an empty inner input (`[[] []]`); step-level
  requirements/hints with process > step > workflow precedence and
  requirements beating hints; `cwl:requirements` in the input object
  (`fleur.process/apply-job-requirements`).
- Left for WF: `wf_step_access_undeclared_param` (needs step jobs restricted to
  the run process's declared inputs *and* parameter references to a missing
  field to be an error, as in cwltool), `staging-basename` (a File renamed by
  an ExpressionTool must be staged under its new basename), InplaceUpdate
  (`modify_*_content`), `invalid_syntax_*_workflow` (version-mixing
  validation), `Operation`.

Notes from WP-CONF-TAIL (350 -> 377/378; required 84/84, workflow 173/173,
command_line_tool 194/195):
- Done: `fleur.validate` (input types + File formats before anything runs,
  CommandLineTool output types, negative `timelimit`, cwlVersion feature
  checks over `run:` refs); strict parameter references as in cwltool;
  step jobs restricted to the run process's declared inputs; explicit
  `basename` kept, renamed inputs / non-sibling secondaryFiles staged as
  symlinks under `<task>/in/<n>/`; InplaceUpdate (writable IWD entries
  symlinked, original bind-mounted rw under Docker); absolute IWD entrynames
  (only with DockerRequirement in `requirements`) mounted from `<task>/iwd/`;
  `docker run --mount` instead of `-v` (paths with `:`); ExpressionTool
  inputs get `loadListing`, and a parameter's own `loadListing` re-reads a
  Directory that already carries a (possibly stale) listing.
- Deliberate leniency: a File without `format` is accepted for a parameter
  that declares one (cwltool rejects it), and format mismatches are not
  reported when the document loads `$schemas` ontologies (no subclass /
  equivalentClass reasoning yet). ExpressionTool outputs are not type-checked
  (cwltool doesn't either).
- `networkaccess` failed only in the cloud sandbox (the HTTPS proxy's
  self-signed certificate breaks the redirect); run locally with Docker it
  passes (2026-12-05: 378/378). Under `--container-engine apptainer` it is
  378/378 as well since `--no-eval` (the image runscript used to re-`eval`
  the argv, losing quotes).

## Phase 3: HPC (main deployment target) ✅
- ✅ **WP-APPTAINER**: Apptainer/Singularity runtime (`fleur.apptainer`):
  `docker://` images pulled once into a SIF cache (`container.apptainer.cacheDir`;
  lock + atomic rename; retries with backoff; docker-daemon fallback),
  `--bind`/`--mount` for the engine-neutral mount plan, `--containall`/
  `--cleanenv`, `--home`/`--pwd`, env via `APPTAINERENV_*`,
  `--net --network none` (unprivileged) without NetworkAccess, `--nv` for GPUs.
- ✅ **WP-SLURM**: SLURM executor (`fleur.executor.slurm`): `#SBATCH` header
  (`--cpus-per-task`, `--mem`, `--time`, `--gres`, partition/account/qos/
  clusterOptions), `sbatch --parsable` with queue-size cap, rate limit and
  retries; one batched `squeue -t all` poller with `sacct`/`scontrol`
  fallbacks; `.exitcode` with NFS-lag tolerance; kill reasons for retries
  (OOM, TIMEOUT, NODE_FAIL, PREEMPTED; slurmstepd log messages); `scancel` on
  cancel/shutdown/Ctrl-C; ToolTimeLimit enforced in the wrapper. Tested with
  fake shims and on a real single-node SLURM (`scripts/dev-slurm.sh`); still
  to verify on a production cluster.
- ✅ **WP-CONFIG**: `fleur.config`: `~/.fleur/config.yml`, `./fleur.yml`, `-c`,
  `-p` profiles, validated with key paths and hints; executor, SLURM
  settings, container engine, per-step settings by glob, retry policy
  (`maxRetries`, `retryOn`, memory/time escalation with caps) implemented in
  `fleur.task` for every executor. Docs: `docs/config.md`, `docs/slurm.md`.
- Later: `fleur.yml` env-var expansion; site profiles; job arrays for big
  scatters; per-task `sacct` resource usage in a trace file (Phase 4).

## Phase 4a: Inputs without a job file ✅

Done (`fleur.inputs`, docs: `docs/inputs.md`): input flags with `--help`,
samplesheets (CSV/TSV/JSON/JSON-lines/YAML; line/column errors; extra
columns warned), `--sheet`/`--map` for parallel arrays, file-pair discovery,
`--make-template`/`--make-samplesheet`, and `runs/<id>/inputs.json`. Also:
absent optional record fields are now null (cwltool's input normalization).
Examples: `workflows/read-qc/`, `workflows/multi-sample-variant-calling/`, and
the synthetic dataset `workflows/test-data/short-reads/` (known SNPs).
Still open: a `fleur inputs` subcommand once there is a `fleur` CLI (Phase 4),
`fleur log` showing the recorded inputs.

Nextflow users rarely write a params file: they pass flags, point at a directory
or hand over a samplesheet. CWL runners mostly expect a hand-written job
YAML/JSON. The spec only requires an *input object*; how a runner builds it is
up to the runner. Fleur's typed inputs make a samplesheet pattern safer than in
Nextflow (no separate schema plugin needed). Every layer below only builds the
input object, so validation, caching and `--resume` are unchanged.

1. **Flags derived from the document's inputs** (cwltool parity):
   `fleur run wf.cwl --reference ref.fa --threads 8`. Values are parsed by
   declared type (`File`/`Directory` paths relative to the cwd, `int`,
   `float`, `boolean` as a bare flag or `--no-x`, enums checked). Arrays take
   repeated flags or a quoted glob (`--reads 'data/*.fq.gz'`, sorted). A job
   file can still be given; flags override its values. `fleur run wf.cwl
   --help` lists inputs with type, `doc`, default and whether required.
   Mind name clashes with Fleur's own options (e.g. put input flags after `--`
   or the document, as cwltool does).
2. **Samplesheets** (CSV/TSV) for array-of-record inputs: `--samples
   sheet.csv` fills `samples: record[]`, matching columns to field names and
   converting cells by field type (File paths relative to the sheet; empty
   cell = null for optional fields). Errors name the row and column (missing
   file, unknown/missing column, bad value) before anything runs. For
   workflows written as parallel arrays (`ids: string[]`, `r1s: File[]` with a
   dotproduct scatter): `--sheet sheet.csv --map id=ids,r1=r1s` fills several
   inputs from columns. Consider YAML/JSON-lines sheets too.
3. **Directory discovery** (like Nextflow's `fromFilePairs`): `--samples
   'fastq/*_R{1,2}.fastq.gz'` groups matches by the non-varying part into one
   record per sample; `{1,2}` alternatives map to the record's File fields in
   order (`r1`, `r2`), and the group key fills a `string` id field.
4. **Templates**: `fleur inputs wf.cwl` prints a job-file skeleton (YAML with
   types and docs as comments, like `cwltool --make-template`), and with
   `--sheet INPUT` a CSV header for that record input.
5. **Record what was resolved**: write the final input object into the run's
   history (`runs/<id>/inputs.json`), so a flag/sheet-driven run can be
   reproduced exactly and shown by `fleur log`.

Docs: a "Running without a job file" page with an nf-core-style samplesheet
example (the variant-calling workflow over several samples).

## Phase 4: UX
- `fleur run` CLI (keep `cwl-runner` compatibility for conformance).
- Trace file (`trace.tsv`: task, hash, status, exit, duration, cpu/mem where
  known), HTML run report + timeline, DAG rendering (ubergraph → dot/mermaid).
- `fleur log` (list past runs, show a task's dir/command/stderr) and `fleur
  clean`.
- Error messages that show the failing step, command, stderr tail and work dir.
- Input validation before any task launches (types, missing files) with
  readable messages.

## Phase 5 (stretch): AWS Batch
- S3 staging layer (inputs/outputs as `s3://` URIs), Batch job definitions and
  queues, a wrapper that stages in/out on the worker, and spot-retry handling.

## Phase 6: Clojure-native — a pipeline run is a value you can hold

The idea that sets Fleur apart from other engines: a run's live state is
plain, immutable data that you can hold in a REPL, browse with datafy/nav,
query, and act on. The task-as-data design (Phase 1) already makes most of
this cheap. Order matters: each step is useful on its own. Not gated on
Phase 5: 6a/6b can start any time, and 6a should land before the Phase 4
report/`fleur log` work so those build on the same navigation model.

### 6a.0 Event stream + run state ✅
- `fleur.events`: every lifecycle event is recorded into the run's sink, folded
  into a state value by a pure reducer, and appended to
  `.fleur/runs/<id>/events.jsonl`; `replay` rebuilds the identical state, so
  live and finished runs look the same. The live progress display renders this
  state. This is the source for 6a (handle, datafy/nav), 6c (`snapshot`,
  `subscribe`), and Phase 4's trace file and `fleur log`.

### 6a. Navigable run state (datafy/nav) + Portal ✅
- `fleur.api/run!` starts a run in the background and returns a **handle**:
  `@h` is the live state (navigable), `status`, `result` (blocks; throws on
  failure), `cancel!` (honored even before the run starts; the run ends
  `:cancelled`), `live` (an atom Portal watches). Inputs as a map, a job file
  or CLI input flags (`["--samples" "sheet.csv"]`).
- datafy/nav: run → `:steps` (each with its sub-steps and tasks) → task →
  `:files` (`.command.sh`, `.command.run`, stdout/stderr/log, `.task.edn`,
  `.outputs.edn`, `out/`) → contents (size-capped); run → `:files`
  (`run.edn`, `inputs.json`, `events.jsonl`).
- Provenance: `task-start` records each task's input files and a new
  `task-outputs` event its output files (path, size, mtime, checksum), for
  executed and cached tasks; navigating from a task input lands on the task
  that produced it.
- Past runs: `runs`, `load-run` (replayed from `events.jsonl`) behave like
  live handles. Timeline: `events`, `states`, `state-at` (by event number or
  time) to scrub through a run.
- Docs: `docs/repl.md` ("Exploring a run from the REPL").
- Follow-ups ✅: the output object is recorded (`run-outputs` event), so a
  past run's `result` works; per-task resource usage (wall/user/sys seconds,
  max RSS) from GNU time in `.command.run` (`.command.usage`, on `task-done`
  as `:usage`) for local and apptainer tasks, also under SLURM.
- Still to do: usage for Docker tasks (`docker stats`/cgroup), SLURM
  `sacct` figures as a cross-check, and live (in-flight) usage sampling for
  the cockpit.

### 6b. REPL-driven pipeline development ✅
- `fleur.api`: `tasks`/`task`/`failed` find tasks by step glob or label;
  `shell-cmd` gives a command to rerun one by hand; `rerun!` re-reads the
  document, reuses the recorded inputs and options and resumes (unchanged
  tasks cached; `:from` forces steps, `:steps` overrides step settings,
  `:inputs` merges new inputs); `retry!` reruns a task's step with new
  settings (`{:mem "32G"}`) as part of a rerun. Past runs (`load-run`)
  rerun from `run.edn` + `inputs.json`.
- Engine: `:fleur.engine/force` (step globs never taken from the cache).
- Docs: "Fix and rerun" in `docs/repl.md`.

### 6c. Run protocol + attach/detach (protocol ✅, attach to do)
- ✅ Protocol v1 (`docs/protocol.md`): JSON-RPC 2.0 lines over the run's
  Unix socket (`control.json` names it), Malli schemas in `fleur.protocol`
  (requests validated with readable errors; JSON Schema generated into
  `docs/protocol.schema.json`), `fleur.server`: `hello`, `snapshot`,
  `subscribe` (backlog from `since`, then live, no gaps), `nav` (depth-limited
  nav over the 6a views), `read` (page/tail work-dir files), `cancel`. On by
  default for the CLI and `api/run!`.
- Still to do: `fleur attach`, more actions (retry a task, pause/resume,
  change step settings), optional TCP. The original plan follows.

- The engine stays headless and publishes run state as a value plus an event
  stream (step/task lifecycle, executor/SLURM state, resource use).
- A small, **language-neutral** protocol, so clients need not be Clojure:
  JSON lines (or JSON-RPC 2.0) over a Unix socket in the run's history dir
  (`.fleur/runs/<id>/control.sock`), optional TCP. Versioned from day one
  (`hello` handshake with protocol version + capabilities).
- Messages: `snapshot` (current run state), `subscribe` (event stream),
  `nav {path}` (expand one level), `read {path, offset, limit}` (tail/page a
  work-dir file), `action` (cancel task/step, retry with overrides,
  pause/resume scheduling, change a step's settings for new tasks).
- **datafy/nav over the wire**: every node has a stable path, e.g.
  `["steps" "align" "tasks" 3 "files" "stderr"]`. In-process that path is a
  chain of `nav` calls; over the wire it is a `nav` request, so clients load
  children lazily. One navigation model serves the REPL, Portal, the cockpit,
  and later a web dashboard, editor integrations and scripts
  (`fleur attach --json | jq`).
- `fleur attach <run>` connects to a run in another process; detaching never
  affects it. Cluster pattern: start the run in tmux on the head node, attach
  from anywhere.
- Spec the protocol in `docs/protocol.md`; a conformance-style test drives a
  run through a socket client.

### 6d. Cockpit TUI (separate client) (scaffold ✅)
- ✅ Scaffold in `tui/` (Go 1.27, Bubble Tea v2 + Lip Gloss v2):
  `fleur-tui [-w WORKDIR] [RUN]` follows a live run over the control socket
  (`hello`, `subscribe` from 0, `read` for the stderr pane, `cancel`) or
  replays a finished run's `events.jsonl`; header/counts, steps with scatter
  progress, task table (status, exit, wall time, peak RSS), stderr tail.
  Go was chosen over Textual (the spike step is skipped).
- A separate program speaking the 6c protocol, so it can use the best TUI
  stack available rather than a JVM one (Lanterna/JLine 3 feel dated).
  Pick by a short spike (a step list + task table + stderr tail + mouse, over
  SSH and in tmux):
  - **Go + Bubble Tea** (Charm: Lip Gloss, Bubbles): polished, Elm
    architecture (close to re-frame), and a single static binary to copy to
    a cluster head node. Leading candidate.
  - **Python + Textual**: richest widgets (DataTable, Tree that maps onto
    nav, CSS-like layout), excellent mouse support, can also serve in a
    browser; deployment on clusters via `pipx`/`uv tool install`.
  - Rust + Ratatui: capable but lower-level; only if there's another reason.
- A k9s-style live view: DAG/step list with status and scatter progress, task
  table filtered by status, tailing stderr pane, SLURM pending/running counts
  and job states, resource use per task, run summary.
- Actions at a keypress or click: cancel a task/step, retry with more memory or
  time, pause/resume scheduling, open a shell in a task's work dir, copy the
  command, jump to outputs, drill into any value (nav).
- Launch: `fleur attach <run>` execs the cockpit binary when installed
  (`fleur run --tui` starts the run and attaches). The plain stderr view stays
  the default (batch/CI friendly).
- Cost: a second codebase and a protocol to version; keep the protocol small
  and data-shaped. Location (this repo under `cockpit/` vs its own repo) to
  decide with the spike.

### 6e. Other Clojure-native ideas
- **CWL as Clojure data**: author workflows as EDN + ordinary functions
  (`(defn bwa-step [ref reads] ...)`), emitting standard CWL YAML, so you get
  Nextflow-style programmability while the result stays portable to cwltool,
  Toil, Arvados.
- **Datalog over run history and provenance** (Datascript/Datalevin): "which
  runs used this reference?", "which steps took >1h this month?", "what
  produced this VCF?". Export CWLProv / RO-Crate from the same data.
- **Malli schemas from CWL types**: one translation that drives CLI-flag and
  samplesheet coercion (Phase 4a), humanized validation errors, JSON Schema
  export, and with test.check **generative testing of tools** (generated valid
  inputs: never crashes; two versions give the same outputs).
- **Clerk notebook run reports**: a live, extensible report (timeline, DAG,
  task table) over the run data, as an option for the Phase 4 report.
