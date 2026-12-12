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
	Select        string    // the task to select (label, tag or name; "" = the first row)
	Filter        string    // task filter: all, active, failed, done
	Open          bool      // unfold every task group
	BySample      bool      // group tasks by sample
	Query         string    // search
	ConfirmCancel bool      // show the cancel prompt
}

// Snapshot renders one frame of the cockpit for `st` as it would appear on
// screen (ANSI text), reading the selected task's stderr from disk.
func Snapshot(run fleur.Run, st *state.State, o SnapshotOptions) string {
	m := New(run, nil, st)
	m.width, m.height, m.now, m.modeLabel = o.Width, o.Height, o.Now, o.Mode
	m.bySample, m.query = o.BySample, o.Query
	for i, f := range filters {
		if f.name == o.Filter {
			m.filter = i
		}
	}
	if o.Open {
		for _, g := range m.groups() {
			m.open[g.Key] = true
		}
	}
	for _, wd := range st.TaskOrder {
		if t := st.Tasks[wd]; o.Select != "" && (t.Label == o.Select || t.Tag == o.Select || t.Name() == o.Select) {
			for _, g := range m.groups() {
				for _, gt := range g.Tasks {
					if gt == t {
						m.open[g.Key] = true
					}
				}
			}
			m.selKey = "t:" + wd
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
