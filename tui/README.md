# fleur-tui — the Fleur cockpit

A terminal view of a Fleur run, built with [Bubble Tea](https://github.com/charmbracelet/bubbletea) v2.
A **running** run is followed live through its control socket (the
protocol in [`../docs/protocol.md`](../docs/protocol.md)); a **finished**
one is replayed from its recorded `events.jsonl`.

This is a scaffold: run header and counts, steps with scatter progress (a
step of a scattered sub-workflow is one row counting its runs:
`per_sample/align 8/40 · 7 running · 23 waiting`, where waiting runs have
started but their tasks wait for the executor), a
task table (status, exit code, wall time, peak memory; tasks are named by
label and [tag](../docs/tags.md), e.g. `stats/2 (sampleC)`), the selected
task's stderr, and cancelling the run.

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

Keys: `↑/↓` or `j/k` select a task, `g/G` first/last, `c` cancel the run
(live; asks to confirm), `q` quit.

## Layout

```
main.go              flags, find the run, live (socket) or replay (events.jsonl)
internal/fleur       run discovery (.fleur/runs/*), events.jsonl, the socket client
internal/state       folds events into the view's state (a mirror of fleur.events)
internal/ui          the Bubble Tea model: Update (keys, events, clock) and View
cmd/snapshot         render frames of recorded runs to HTML (docs, screenshots)
```

`internal/state` deliberately mirrors only what the TUI shows; the Clojure
reducer (`fleur.events/apply-event`) is the reference. Events the TUI does
not know are ignored, so new server events never break it.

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
