package ui

import (
	"time"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
)

// SnapshotOptions describe one rendered frame (for docs and screenshots).
type SnapshotOptions struct {
	Width, Height int
	Now           time.Time // the clock, for elapsed times
	Mode          string    // header label: "live", "replay", ...
	Select        string    // the task label to select ("" = the last task)
	ConfirmCancel bool      // show the cancel prompt
}

// Snapshot renders one frame of the cockpit for `st` as it would appear on
// screen (ANSI text), reading the selected task's stderr from disk.
func Snapshot(run fleur.Run, st *state.State, o SnapshotOptions) string {
	m := New(run, nil, st)
	m.width, m.height, m.now, m.modeLabel = o.Width, o.Height, o.Now, o.Mode
	m.sel = len(st.TaskOrder) - 1
	for i, wd := range st.TaskOrder {
		if t := st.Tasks[wd]; t.Label == o.Select || t.Tag == o.Select || t.Name() == o.Select {
			m.sel = i
		}
	}
	if t := m.selected(); t != nil {
		if msg, ok := m.stderrTail(t.Workdir)().(stderrMsg); ok {
			m.stderr, m.stderrFor = msg.text, msg.workdir
		}
	}
	if o.ConfirmCancel {
		m.confirmCancel, m.status = true, "cancel this run? (y/n)"
	}
	return m.View().Content
}
