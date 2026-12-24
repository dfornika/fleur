# fleur-tui — the Fleur cockpit

A terminal view of a Fleur run, built with [Bubble Tea](https://github.com/charmbracelet/bubbletea) v2.
A **running** run is followed live through its control socket (the
protocol in [`../docs/protocol.md`](../docs/protocol.md)); a **finished**
one is replayed from its recorded `events.jsonl`.

This is a scaffold: run header and counts, steps with scatter progress (a
step of a scattered sub-workflow is one row counting its runs:
`per_sample/align 8/40 · 7 running · 23 waiting`, where waiting runs have
started but their tasks wait for the executor; steps not started yet are
listed dimmed, `· per_sample/merge`, in pipeline order, once their
workflow has started), a
task list (columns: task label, [tag](../docs/tags.md), status, exit code,
time, CPU and peak memory), a detail pane for the selected task, and
cancelling the run. Time, CPU and memory are measured by GNU time (`.command.usage`, not
under Docker): CPU is user+sys time over wall time, so `100%` is one busy
core; until a task ends, time is its elapsed time.

The panes have fixed sizes, set by the terminal size (and the workflow's
step count), not by what they show, so the screen does not jump as tasks
come and go: each pane scrolls instead (a title says `1–20 of 140 · scroll
for more`). The wheel scrolls the pane under the pointer; scrolling the
task list leaves the selection where it is, and moving the selection with
the keys brings it back into view.

The detail pane shows the selected task in tabs (click one, or `1`–`6`):
**overview** (status, exit code, attempt, retry/failure reason, measured
usage, the cores/RAM/time limit it asked for, SLURM job id, work dir, and
its input and output files with sizes and full paths: an input made by
another task links to it, `↳ from per_sample/1/trim (sample002)`, and an
output to the tasks that read it, `↳ read by per_sample/4/align +8 more`;
click a link to select that task, `← back` (or `b`) to return), **command**
(`.command.sh`), **stdout** / **stderr** / **log** (`.command.out` /
`.command.err` / `.command.log`, following the end until scrolled back),
and **files** (the work dir and `out/`, two levels deep, with sizes). A
failed task opens on stderr, the others on the overview, until you pick a
tab, which then stays. Long lines wrap. Files are read through the control
socket for a live run, from disk for a replay; the listing always comes from
disk (the socket is a Unix socket, so the work dir is on this machine).

The task list is grouped by step like the steps pane: a scattered step is
one foldable row counting its tasks by status (`▸ per_sample/call  ✗ 1  ● 8
○ 12  ✓ 579`), with its own values in the columns: tasks ended / total under
status, the time from its first start to its last end, mean CPU and the
highest peak memory; unfolded, its tasks are listed failed first, then
running, waiting, and finished (newest first). Groups with a failure
unfold by themselves, and a failed task is selected until you move. `f`
cycles a filter: all → active (submitted/queued/running) → failed (incl.
retried attempts) → done; while filtering, groups unfold. Selecting a
group header shows the details of its most telling task (failed, else
running, ..., else the newest).

`t` groups the tasks by sample instead: by the outermost scatter job they
belong to (a sample in a per-sample scatter), named by the job's shortest
tag, with the job's steps as a progress line (`▸ sample042 (7)  ✓ qc  – trim
● align  ◌ call 1/3  · merge`: done, skipped, running, waiting, not started).
Samples are listed in scatter order. `/` searches: type to narrow the list
to tasks whose label or tag contains the text (case-insensitive; by
sample, a matching sample name keeps all its tasks), `enter` keeps the
search, `esc` clears it.

## Build and run

```bash
cd tui
go build -o fleur-tui .
./fleur-tui -w ../work            # the most recent run in ../work
./fleur-tui -w ../work brave_curie # a run by name, id or id prefix
./fleur-tui -w ../work -l         # list the runs
```

The work directory defaults to `$FLEUR_WORKDIR`, else `./work` (as the CLI).
Start a run in one terminal (`cwl-runner -w work doc.cwl …`) and
`fleur-tui -w work` in another.

**Mouse.** Everything in the task list works with the mouse: a toolbar
under the Tasks title holds a search box (click it and type; `enter` or a
click elsewhere keeps the search, `✕` clears it), the grouping (`step` /
`sample`) and the status filter (`all` / `active` / `failed` / `done`).
Click a task to select it, a group header to fold or unfold it, a step in
the Steps pane to jump to its tasks, the toggle on the column header
line to unfold every group (`▾ unfold all`; once all are unfolded it
reads `▸   fold all`, the arrow and "fold" staying in place); the wheel scrolls. (The TUI
captures the mouse, so select text in the terminal with shift+drag.)

Keys: `↑/↓` or `j/k` select, `PgUp/PgDn` (`ctrl+u/d`) by 10, `g/G`
first/last, `enter`/`space` fold or unfold a group, `→/←` (`l/h`) unfold /
fold (from a task, onto its group), `+`/`-` unfold / fold all, `f` filter,
`/` search, `t` group by step / by sample, `1`–`6` detail tab, `b` back (after following a link),
`c` cancel the run (live; asks to confirm), `r` rerun a finished run,
`R` rerun it from the selected task's step (both ask to confirm), `o` the
run picker, `q` quit.

### Run picker

`o` lists the work directory's runs, newest first: status, start time,
duration and task counts (from each run's `run-summary` event; a run with
no summary and no socket was killed: `stopped`). Reruns (runs that resumed
another) are indented under the run they resumed, `↻ boring_mirzakhani`,
so a fix-and-rerun chain reads top to bottom. `enter` or a click opens a
run (live through its socket, else replayed); `esc` goes back. The list
refreshes every second while open.

### Rerun

On a finished run started by `cwl-runner`, `r` starts
`cwl-runner -w <workdir> --rerun <run>` in the directory the run was started
in: its own command line again, resumed from it, so every unchanged task is
reused and failed ones run again (after you fixed the tool, its inputs or
the config). `R` adds `--from <step>` for the selected task's step, so that
step runs again even if nothing changed. The new run is detached (it keeps
going if you quit), its output goes to `rerun-<time>.log` in the old run's
directory, and the TUI switches to it as soon as its control socket is up.
`cwl-runner` is found on the PATH, or set `FLEUR_CWL_RUNNER`.

## Layout

```
main.go              flags, find the run, live (socket) or replay (events.jsonl)
internal/ui/picker.go  the run picker (o)
internal/fleur       run discovery (.fleur/runs/*), events.jsonl, the socket client
internal/state       folds events into the view's state (a mirror of fleur.events)
internal/ui          the Bubble Tea model: Update (keys, events, clock) and View
cmd/snapshot         render frames of recorded runs to HTML (docs, screenshots)
```

`internal/state` deliberately mirrors only what the TUI shows; the Clojure
reducer (`fleur.events/apply-event`) is the reference. Events the TUI does
not know are ignored, so new server events never break it.


## Colours and estimates

The theme follows the terminal: light or dark by its background colour, and
full colour, 256 colours or fewer by what it supports. In `tmux`, add
`set -ga terminal-features ',*:RGB'` (before tmux 3.2:
`set -ga terminal-overrides ',*:Tc'`) to `~/.tmux.conf` if your terminal does
true colour. `NO_COLOR` turns colours off.

Inside `tmux` or `screen` the TUI sends only basic cursor commands
(`term.go`), as old versions (tmux 2.7 on RHEL 8) ignore some newer ones and
misplace text.

`~4m left` on a step is its tasks left at the mean duration of those that
ran (cached ones don't count), spread over as many as are running now. The
header has one for the run once every step in progress does; `+` means there
are steps still to start, so it will take longer.

## Rendering frames (docs, screenshots)

`cmd/snapshot` renders frames of the cockpit from recorded runs into one
HTML page, using the TUI's own `View` (`ui.Snapshot`):

```bash
go run ./cmd/snapshot -o frames.html \
  'Live, mid-scatter|../work/.fleur/runs/<id>/events.jsonl|14|nap/2|live|' \
  'Finished|internal/state/testdata/read-qc.events.jsonl|0||replay|'
```

Each argument is `Title|events.jsonl|UPTO_SEQ|TASK_LABEL|MODE|confirm`
(UPTO_SEQ 0 = the whole run; a trailing `confirm` shows the cancel prompt).

## Tests

```bash
go test ./...
```

`internal/state/testdata/read-qc.events.jsonl` is a recorded run of
`workflows/read-qc`; the state and view tests fold it.
