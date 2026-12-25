# Exploring a run from the REPL

A Fleur run is a value you can hold. `fleur.api` starts runs in the
background, returns a handle you can deref at any time, and makes every run,
live or finished, navigable with `clojure.datafy`. Portal, Reveal, Morse or
plain `datafy`/`nav` at the REPL all work.

```bash
clj -M:dev:nrepl
```

```clojure
(require '[fleur.api :as api]
         '[clojure.datafy :as d]
         '[portal.api :as portal])

(def p (portal/open))
(add-tap #'portal/submit)
```

## Starting a run

```clojure
(def h (api/run! "workflows/read-qc/read-qc.cwl"
                 ["--samples" "workflows/test-data/short-reads/samplesheet.csv"]))

h                    ;=> #fleur/run[brave_curie running 3 executed, 0 cached]
(api/status h)       ;=> :running
(tap> (api/live h))  ; a live view in Portal: it updates as the run goes
(api/result h)       ; block for the output object (throws if the run failed)
```

`run!` takes:

- a CWL file path, or an already-loaded process map;
- the inputs: a map, a JSON/YAML job file path, or a vector of CLI input
  flags (the same flags as `fleur inputs doc.cwl` lists; see
  [inputs.md](inputs.md));
- options: those of `fleur.process/run` (`:outdir`, `:resume`, `:cache`,
  `:container-engine`, `:executor-kind`, ...), plus `:workdir` (default
  `$FLEUR_WORKDIR`, else `./work`, as the CLI), and `:config` /
  `:config-files` / `:profiles` / `:no-config` for the run config (by default
  loaded like the CLI does, see [config.md](config.md)).

Other functions on a handle:

| | |
|---|---|
| `@h` | the run state, navigable (below) |
| `(api/state h)` | the same state, as plain data |
| `(api/status h)` | `:starting` `:running` `:succeeded` `:failed` `:cancelled` |
| `(api/done? h)` | finished, whatever the outcome |
| `(api/result h)` / `(api/result h ms)` | the output object; throws on failure |
| `(api/error h)` | the exception a finished run failed with |
| `(api/report! h "run.html")` | write an [HTML report](report.md) of the run |
| `(api/trace! h "trace.txt")` | write a [table of its tasks](report.md#a-table-of-the-tasks); `{:raw? true}` for plain numbers |
| `(api/cancel! h)` | kill in-flight tasks, start nothing new; ends `:cancelled` |
| `(api/live h)` | an atom that tracks the state (Portal watches atoms) |
| `(api/inputs h)` | the input object the run started with (`inputs.json`) |

## The state, and navigating it

`@h` is the run's state as plain data: `:run`, `:counts`, `:workflows`,
`:steps`, `:tasks`, `:images` and `:warnings` (the `fleur.events` namespace
describes its shape). What makes it useful is that its parts are linked. In
Portal, double-click a value to follow it. In code, `api/nav-in` follows one key
after another:

```clojure
(api/nav-in h [:run :outputs :report])                ; the task that made the report
(api/nav-in h [:run :outputs :report :inputs 0])      ; the task that made its first input
(api/nav-in h [:run :outputs :report :source :run])   ; the CWL file of its tool
```

### Trace a result

| from | to |
|---|---|
| a File in `:run` → `:outputs` | the task that made it |
| an entry in a task's `:inputs` | the task that made it, also named by the entry's `:from`; else its contents |
| `:read-by` of an entry in a task's `:outputs` | the tasks that read the file |
| the `:path` of any of these | the file's contents |

This works for resumed runs too, and for outputs published with `:outdir`.

### Look into a task or step

| from | to |
|---|---|
| `:steps` → a step | its `:tasks` (scatter jobs and sub-workflow steps included) and, for a sub-workflow, its `:steps` |
| `:tasks` → a task | its status, exit code, resources, timings, `:usage` (time, CPU and memory; not for Docker tasks), and everything below |
| a task's `:files` | its script, logs, `.task.edn` and `out/` |
| a task's `:step` | the step that ran it |
| `:source` of a step or task | `:step`, its definition in the workflow; `:workflow` and `:run`, which lead to the workflow's and the tool's CWL files |
| `:resumed-from` of a cached task | the task that really ran, in the earlier run |

`:source` shows the CWL files as they are now, so if you edited one since the
run, you see the edited version.

### Move between runs

In `:run`, `:resumed-from` leads to the run this one resumed and `:reruns` to
the runs that resumed it. `:document` leads to the workflow's CWL file, and
`:inputs` shows what the run was started with.

### Files open as data

| file | shows as |
|---|---|
| JSON, JSON Lines, EDN, YAML, CWL | data |
| CSV, TSV | a vector of maps by column name, or of rows if there is no header |
| other text, also gzipped | text, up to 256K characters |
| a binary file | its path and size |
| a directory | its entries |

For the text of a data file, use `(api/file-text path)`. Files over 8 MiB are
always shown as text.

For example, everything that went into a final report:

```clojure
(def report (api/nav-in h [:run :outputs :report]))
(map :from (:inputs report))
;=> ("stats/0 (sampleA)" "stats/1 (sampleB)" "stats/2 (sampleC)" "stats/3 (sampleD)")
(first (api/nav-in report [:outputs 0]))              ; the first row of the report
;=> {"id" "sampleA", "layout" "paired", "reads" "3000", …}
(api/nav-in report [:inputs 2 :files :command.err])   ; sampleC's stderr
```

## Past runs

Every run is recorded in `<workdir>/.fleur/runs/`. A past run comes back as a
handle rebuilt from its `events.jsonl`, and it navigates the same way
(`api/result` gives a succeeded run's recorded output object):

```clojure
(api/runs)                       ; newest first: name, status, start, tasks...
(def old (api/load-run "brave_curie"))   ; a name, a run id or prefix; nil = last
(api/load-run "path/to/work" nil)        ; another work dir
```

## Scrubbing through a run

The event log is the run's history, so any moment can be reconstructed:

```clojure
(count (api/events h))           ; every recorded event
(api/state-at h 12)              ; the state after event 12
(api/state-at h #inst "2026-12-05T18:30:00Z")   ; as of a time
(api/states h)                   ; every intermediate state (lazy)
```

A failed run shows where it stopped: the failing task is `:failed` with its
exit code, and the steps and tasks that were still running are `:cancelled`.

## Fix and rerun

When a run fails, the failed task is data, and the fix-rerun loop reuses
everything that did not change. (Outside the REPL, `fleur rerun RUN
[--from STEP]` and the TUI's `r`/`R` keys do the same for a run started by
`cwl-runner`.)

```clojure
(api/failed h)                  ; the failed tasks, navigable
(def t (api/task h "count"))    ; one task: a step name, path or label ("stats/2"),
                                ; tag ("sampleC") or step:tag ("stats:sampleC")
(:exit t)
(api/shell-cmd t)               ;=> "bash /…/work/ab/cdef…/.command.run"  (rerun by hand)

;; edit the tool or workflow file, then:
(def h2 (api/rerun! h))         ; same document (read again), inputs and options;
                                ; unchanged tasks come from the cache
```

`rerun!` resumes from the run: a task runs again only if its tool, inputs or
settings changed, so editing one tool reruns that step and whatever its
outputs feed. Overrides:

```clojure
(api/rerun! h {:from "call"})                    ; force a step (and so what follows)
(api/rerun! h {:steps {"align" {:cpus 8}}})      ; step settings, as in the config
(api/rerun! h {:inputs {:min_qual 30}})          ; merged over the recorded inputs
(api/rerun! h {:doc "other.cwl"})                ; another document
(api/retry! t {:mem "32G" :time "2h"})           ; rerun t's step with new settings
```

`retry!` is a `rerun!` of the task's run with `:from` its step and the
settings for that step: upstream tasks are reused and the rest of the
workflow continues. A past run reruns the same way: `(api/rerun!
(api/load-run "brave_curie"))` uses its recorded document and `inputs.json`.

`tasks` takes a step glob like the config's `steps` (`"sample/*"`, `"ma*"`);
`task` wants exactly one job and lists the candidates otherwise.

## Library notes

- Fleur is quiet as a library; call `(fleur.log/init! {})` for the stderr
  view (`{:log-file "run.edn"}` for a log file).
- Handles read their fields through `ILookup`, so a handle held from before a
  REPL reload of `fleur.api` keeps working.
