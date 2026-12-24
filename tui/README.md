# fleur-tui — the Fleur cockpit

A terminal view of a Fleur run, built with [Bubble Tea](https://github.com/charmbracelet/bubbletea) v2.
A **running** run is followed live through its control socket (the
protocol in [`../docs/protocol.md`](../docs/protocol.md)); a **finished**
one is replayed from its recorded `events.jsonl`.

**Using it:** see [Watching a run](../docs/tui.md) in the documentation. This
page is for working on it.

## Build

```bash
cd tui
go build -o fleur-tui .
./fleur-tui -w ../work      # or, once built into ../target: fleur watch
```

## How it behaves

- **Steady layout.** The panes have fixed sizes, set by the terminal size and
  the workflow's step count, not by what they show, so nothing jumps as tasks
  come and go. Each pane scrolls instead.
- **Selection.** Scrolling leaves the selection where it is. Groups with a
  failure unfold by themselves, and a failed task is selected until the user
  moves. A failed task opens on stderr, others on the overview, until the user
  picks a tab.
- **Files** are read through the control socket for a live run and from disk
  for a replay. The file listing always comes from disk (the socket is a Unix
  socket, so the work dir is on this machine).
- **Rerun** starts a detached `cwl-runner -w <workdir> --rerun <run>` in the
  directory the run was started in. Its output goes to `rerun-<time>.log` in
  the old run's directory, and the TUI switches to the new run once its socket
  is up.
- **Run picker.** A run with no summary and no socket was killed: `stopped`.
- **Old terminals.** Inside `tmux` or `screen` the TUI sends only basic cursor
  commands (`term.go`), as old versions (tmux 2.7 on RHEL 8) ignore some newer
  ones and misplace text.
- **Time left** (`internal/state/eta.go`) is a step's tasks left at the mean
  duration of those that ran (cached ones don't count), spread over as many as
  are running now. `fleur.log/step-etas` does the same calculation: change both
  together.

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
