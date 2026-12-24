package ui

import (
	"fmt"
	"sort"
	"strings"
	"time"

	tea "charm.land/bubbletea/v2"
	"github.com/charmbracelet/x/ansi"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
)

// The run picker (`o`): the work directory's runs, newest first, each
// followed by its reruns (runs resuming it), indented.

type runsMsg struct {
	runs  []fleur.Run
	depth []int
	err   error
}

// treeOrder orders runs for the picker: chains of reruns stay together
// under the run they started from (newest chain first), each rerun after
// the run it resumed, indented by its depth (capped at 3).
func treeOrder(runs []fleur.Run) ([]fleur.Run, []int) {
	byID := map[string]fleur.Run{}
	for _, r := range runs {
		byID[r.ID] = r
	}
	children := map[string][]fleur.Run{}
	var roots []fleur.Run
	for _, r := range runs {
		if _, ok := byID[r.ResumedFrom]; ok && r.ResumedFrom != r.ID {
			children[r.ResumedFrom] = append(children[r.ResumedFrom], r)
		} else {
			roots = append(roots, r)
		}
	}
	var latest func(r fleur.Run) int64 // the newest start in r's chain
	latest = func(r fleur.Run) int64 {
		t := r.Start
		for _, c := range children[r.ID] {
			t = max(t, latest(c))
		}
		return t
	}
	sort.SliceStable(roots, func(i, j int) bool { return latest(roots[i]) > latest(roots[j]) })
	var out []fleur.Run
	var depth []int
	var walk func(r fleur.Run, d int)
	walk = func(r fleur.Run, d int) {
		out, depth = append(out, r), append(depth, min(d, 3))
		cs := children[r.ID]
		sort.SliceStable(cs, func(i, j int) bool { return cs[i].Start < cs[j].Start })
		for _, c := range cs {
			walk(c, d+1)
		}
	}
	for _, r := range roots {
		walk(r, 0)
	}
	return out, depth
}

// loadRuns lists the runs for the picker.
func (m Model) loadRuns() tea.Cmd {
	workdir := m.workdir()
	return func() tea.Msg {
		runs, err := fleur.Runs(workdir)
		rs, depth := treeOrder(runs)
		return runsMsg{rs, depth, err}
	}
}

// openRun switches the TUI to `run`: live through its socket, else replayed.
func openRun(run fleur.Run) tea.Cmd {
	return func() tea.Msg {
		if c, err := fleur.Connect(run, "fleur-tui"); err == nil {
			return switchMsg{run: run, client: c, note: "showing " + run.Name}
		}
		evs, err := fleur.ReadEvents(run.EventsFile())
		if err != nil {
			return statusMsg("cannot read run " + run.Name + ": " + err.Error())
		}
		return switchMsg{run: run, st: state.Fold(evs), note: "showing " + run.Name}
	}
}

// runStatus is a run's status for the picker: running while it has a
// control socket, else its summary's, else "stopped" (killed before it
// could write one).
func runStatus(r fleur.Run) string {
	switch {
	case r.Live():
		return "running"
	case r.Status != "":
		return r.Status
	}
	return "stopped"
}

var runIcon = map[string]string{"running": "●", "succeeded": "✓", "failed": "✗", "cancelled": "⊘", "stopped": "?"}
var runColor = map[string]string{"running": "running", "succeeded": "succeeded", "failed": "failed",
	"cancelled": "cancelled", "stopped": "skipped"}

// when is a start time: the time of day today, else the date.
func when(ms int64, now time.Time) string {
	if ms == 0 {
		return ""
	}
	t := time.UnixMilli(ms)
	if y, d := t.YearDay(), t.Year(); y == now.YearDay() && d == now.Year() {
		return t.Format("15:04")
	}
	return t.Format("Jan 2 15:04")
}

// pickerLines renders the picker's rows (one per run) for `width`.
func (m Model) pickerLines(width int) []string {
	nameW := 4
	for i, r := range m.runs {
		nameW = max(nameW, 2*m.runDepth[i]+len(r.Name))
	}
	var out []string
	for i, r := range m.runs {
		st := runStatus(r)
		indent := ""
		if d := m.runDepth[i]; d > 0 {
			indent = padR("", 2*(d-1)) + "↻ "
		}
		name := r.Name
		if name == "" {
			name = r.ID[:min(8, len(r.ID))]
		}
		span := ""
		if r.Start > 0 {
			end := r.End
			if end == 0 && r.Live() {
				end = m.now.UnixMilli()
			}
			if end > 0 {
				span = dur(end - r.Start)
			}
		}
		tasks := ""
		if r.Status != "" {
			tasks = fmt.Sprintf("%d executed, %d cached", r.Executed, r.Cached)
		}
		shown := ""
		if r.ID == m.run.ID {
			shown = "  ◀ shown"
		}
		line := colored(runColor[st], runIcon[st]) + " " + padR(indent+name, nameW) + "  " +
			colored(runColor[st], padR(st, 9)) + "  " + padL(when(r.Start, m.now), 12) + "  " +
			dim.Render(padL(span, 7)) + "  " + padR(tasks, 24) + bold.Render(shown)
		out = append(out, truncANSI(line, width))
	}
	return out
}

// pickerWindow is the range of runs shown in `rows` lines, keeping the
// selection in view.
func (m Model) pickerWindow(rows int) (start, end int) {
	n := len(m.runs)
	start = min(max(0, m.pick-rows+1), max(0, n-rows))
	if m.pick < start {
		start = m.pick
	}
	return start, min(n, start+rows)
}

// pickerRows is how many runs fit on screen.
func (m Model) pickerRows() int { return max(3, max(16, m.height)-headerH-1-2-1) }

// pickerView is the picker pane: a title, column heads and the runs.
func (m Model) pickerView(inner int) string {
	rows := m.pickerRows()
	start, end := m.pickerWindow(rows)
	lines := m.pickerLines(inner)
	title := head.Render("Runs") + dim.Render("  in "+m.workdir())
	if len(m.runs) > rows {
		title += dim.Render(fmt.Sprintf("  ·  %d–%d of %d", start+1, end, len(m.runs)))
	}
	out := []string{title, dim.Render("  newest first · ↻ reruns under the run they resumed")}
	for i := start; i < end; i++ {
		l := lines[i]
		if i == m.pick {
			l = selSty.Render(ansi.Strip(l))
		}
		out = append(out, l)
	}
	if len(m.runs) == 0 {
		out = append(out, dim.Render("no runs"))
	}
	return strings.Join(out, "\n")
}

// pickerKey handles a key while the picker is shown.
func (m Model) pickerKey(key string) (Model, tea.Cmd) {
	switch key {
	case "q", "ctrl+c":
		return m, tea.Quit
	case "esc", "o":
		m.picking = false
	case "down", "j":
		m.pick = min(m.pick+1, max(0, len(m.runs)-1))
	case "up", "k":
		m.pick = max(m.pick-1, 0)
	case "home", "g":
		m.pick = 0
	case "end", "G":
		m.pick = max(0, len(m.runs)-1)
	case "enter", "space":
		return m.pickRun()
	}
	return m, nil
}

// pickRun opens the selected run (or just closes the picker on the one shown).
func (m Model) pickRun() (Model, tea.Cmd) {
	if m.pick >= len(m.runs) {
		return m, nil
	}
	r := m.runs[m.pick]
	m.picking = false
	if r.ID == m.run.ID {
		return m, nil
	}
	m.status = "opening " + r.Name + "…"
	return m, openRun(r)
}

// pickerClick selects (and opens) the run clicked at line y.
func (m Model) pickerClick(y int) (Model, tea.Cmd) {
	start, end := m.pickerWindow(m.pickerRows())
	if i := start + y - headerH - 2; i >= start && i < end {
		m.pick = i
		return m.pickRun()
	}
	return m, nil
}

// RunList is the runs as a plain table, in the order given (`fleur runs`).
func RunList(runs []fleur.Run, now time.Time) string {
	rows := [][]string{{"NAME", "STATUS", "STARTED", "TOOK", "TASKS", "ID"}}
	for _, r := range runs {
		started, took, tasks := "", "", ""
		if r.Start > 0 {
			started = time.UnixMilli(r.Start).Format("2006-01-02 15:04")
			end := r.End
			if end == 0 && r.Live() {
				end = now.UnixMilli()
			}
			took = dur(end - r.Start)
		}
		if r.Status != "" {
			tasks = fmt.Sprintf("%d ran", r.Executed)
			if r.Cached > 0 {
				tasks += fmt.Sprintf(", %d reused", r.Cached)
			}
		}
		rows = append(rows, []string{r.Name, runStatus(r), started, took, tasks, r.ID[:min(8, len(r.ID))]})
	}
	widths := make([]int, len(rows[0]))
	for _, row := range rows {
		for i, c := range row {
			widths[i] = max(widths[i], len(c))
		}
	}
	var b strings.Builder
	for _, row := range rows {
		line := ""
		for i, c := range row {
			line += padR(c, widths[i]) + "  "
		}
		b.WriteString(strings.TrimRight(line, " ") + "\n")
	}
	return b.String()
}
