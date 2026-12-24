// Package ui is the Bubble Tea model of the cockpit: a header with the run's
// status and counts, the steps with scatter progress, a task table, and the
// selected task's stderr.
package ui

import (
	"fmt"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	tea "charm.land/bubbletea/v2"
	"charm.land/lipgloss/v2"
	"github.com/charmbracelet/x/ansi"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
	"github.com/fleur-cwl/fleur/tui/internal/state"
)

// Model is the cockpit's state. Create it with New.
type Model struct {
	run    fleur.Run
	client *fleur.Client // nil when replaying a finished run
	st     *state.State

	selKey        string          // selected row: rowKey (group or task)
	selIdx        int             // its last position, for when the row goes away
	open          map[string]bool // task group key -> unfolded (the user's choice)
	filter        int             // index into filters
	bySample      bool            // group tasks by sample (scatter job) instead of step
	query         string          // search: tasks whose name (label + tag) contains it
	searching     bool            // typing the query
	tab           int             // detail pane tab (index into tabs); -1 = by the task's status
	text, missing string          // what the detail pane's tab read (or why not)
	textFor       string          // the detailKey it belongs to
	shownKey      string          // the detailKey last shown, to reset scroll on change
	taskTop       int             // first task row shown
	free          bool            // the wheel scrolled the task list away from the selection
	stepTop       int             // first step shown
	scroll        int             // detail pane: lines scrolled (back from the end for logs)
	back          []string        // selections before following links (detail pane), for back
	width, height int
	confirm       string // "cancel" or "rerun": waiting for y/n; "leave": for c or q
	started       string // the id of the run started for this view (`fleur run --watch`)
	rerunFrom     string // the step glob to rerun from ("" = just resume)
	rerunning     bool   // a rerun is starting
	picking       bool   // the run picker is shown (o)
	runs          []fleur.Run
	runDepth      []int // the picker's indentation per run (reruns under their run)
	pick          int   // the picker's selection
	disconnected  bool
	status        string // a transient message for the footer
	now           time.Time
	light, plain  bool   // the terminal: a light background; fewer than 256 colours
	modeLabel     string // overrides the header's live/replay label (snapshots)
}

// New is the model for `run`: live through `client`, or (client nil) a
// replay of the already-folded state `st`.
func New(run fleur.Run, client *fleur.Client, st *state.State) Model {
	if st == nil {
		st = state.New()
	}
	return Model{run: run, client: client, st: st, now: time.Now(), width: 100, height: 30,
		open: map[string]bool{}, tab: -1}
}

// Started marks the run as started for this view (`fleur run --watch`): there
// ctrl+c, which would stop it had it been started without, asks what to do.
func (m Model) Started() Model {
	m.started = m.run.ID
	return m
}

// live: the run shown is running, and this view can cancel it.
func (m Model) live() bool {
	return m.client != nil && !m.disconnected && m.st.Run.Status == "running"
}

func (m Model) cancel() tea.Cmd {
	c := m.client
	return func() tea.Msg {
		if err := c.Cancel(); err != nil {
			return statusMsg("cancel failed: " + err.Error())
		}
		return statusMsg("cancelling…")
	}
}

// filters narrow the task list by status.
var filters = []struct {
	name  string
	match func(status string) bool
}{
	{"all", func(string) bool { return true }},
	{"active", func(s string) bool { return s == "running" || s == "submitted" || s == "queued" }},
	{"failed", func(s string) bool { return s == "failed" || s == "retried" || s == "cancelled" }},
	{"done", func(s string) bool { return s == "succeeded" || s == "cached" }},
}

// row is one line of the task list: a step's group header (t nil) or a task.
type row struct {
	g     *state.TaskGroup
	t     *state.Task
	depth int // 1 for a task under a group header
}

func rowKey(r row) string {
	if r.t == nil {
		return "g:" + r.g.Key
	}
	return "t:" + r.t.Workdir
}

// isOpen: a group is unfolded if the user said so; by default when it has
// failures, or while a filter narrows the list.
func (m Model) isOpen(g *state.TaskGroup) bool {
	if v, ok := m.open[g.Key]; ok {
		return v
	}
	return g.Count["failed"] > 0 || m.filter != 0 || m.query != ""
}

// groups are the task groups in the current grouping.
func (m Model) groups() []*state.TaskGroup {
	if m.bySample {
		return m.st.SampleGroups()
	}
	return m.st.TaskGroups()
}

// shows reports whether the status filter and the search keep task t of
// group g (a search matching a sample group's name keeps all its tasks).
func (m Model) shows(g *state.TaskGroup, t *state.Task) bool {
	if !filters[m.filter].match(t.Status) {
		return false
	}
	if m.query == "" {
		return true
	}
	q := strings.ToLower(m.query)
	return strings.Contains(strings.ToLower(t.Name()), q) ||
		m.bySample && strings.Contains(strings.ToLower(g.Name), q)
}

// rows are the task list's lines: per step, a group header for scattered
// tasks (its tasks below it when unfolded) or the step's one task.
func (m Model) rows() []row {
	var out []row
	for _, g := range m.groups() {
		var ts []*state.Task
		for _, t := range g.Tasks {
			if m.shows(g, t) {
				ts = append(ts, t)
			}
		}
		if len(ts) == 0 {
			continue
		}
		if !g.Fold() {
			out = append(out, row{g: g, t: ts[0]})
			continue
		}
		out = append(out, row{g: g})
		if m.isOpen(g) {
			for _, t := range ts {
				out = append(out, row{g: g, t: t, depth: 1})
			}
		}
	}
	return out
}

// cursor is the selected row's index in rows. Until the user selects
// something, a failed task is selected if there is one.
func (m Model) cursor(rows []row) int {
	for i, r := range rows {
		if rowKey(r) == m.selKey || m.selKey == "" && r.t != nil && r.t.Status == "failed" {
			return i
		}
	}
	return max(0, min(m.selIdx, len(rows)-1))
}

func (m *Model) selectRow(rows []row, i int) {
	if i < 0 || i >= len(rows) {
		return
	}
	m.selKey, m.selIdx = rowKey(rows[i]), i
}

// groupHead is the index of the header row of `g`.
func groupHead(rows []row, g *state.TaskGroup) int {
	for i, r := range rows {
		if r.t == nil && r.g.Key == g.Key {
			return i
		}
	}
	return -1
}

type (
	// an event from client c (dropped once the TUI switched to another run)
	eventMsg struct {
		ev fleur.Event
		c  *fleur.Client
	}
	closedMsg struct{ c *fleur.Client }
	tickMsg   time.Time
	statusMsg string
	// the rerun started: show it (live through client, or replayed st)
	switchMsg struct {
		run    fleur.Run
		client *fleur.Client
		st     *state.State
		note   string // for the footer
	}
	rerunFailedMsg string
)

func waitEvent(c *fleur.Client) tea.Cmd {
	return func() tea.Msg {
		ev, ok := <-c.Events()
		if !ok {
			return closedMsg{c}
		}
		return eventMsg{ev, c}
	}
}

// canRerun: the run has ended and `cwl-runner --rerun` can repeat it.
func (m Model) canRerun() bool {
	s := m.st.Run.Status
	return (s == "succeeded" || s == "failed" || s == "cancelled") &&
		m.st.Run.Rerunnable && m.st.Run.Cwd != "" && !m.rerunning
}

// workdir is the run's work directory (absolute).
func (m Model) workdir() string {
	w := filepath.Dir(filepath.Dir(filepath.Dir(m.run.Dir))) // <workdir>/.fleur/runs/<id>
	if a, err := filepath.Abs(w); err == nil {
		return a
	}
	return w
}

// rerun starts `cwl-runner --rerun` for this run and, once the new run is
// up, switches to it.
func (m Model) rerun() tea.Cmd {
	run, workdir, cwd, from := m.run, m.workdir(), m.st.Run.Cwd, m.rerunFrom
	return func() tea.Msg {
		logPath, done, err := fleur.Rerun(workdir, run, cwd, from)
		if err != nil {
			return rerunFailedMsg("rerun failed: " + err.Error())
		}
		nr, err := fleur.WaitForRerun(workdir, run.ID, logPath, done, 2*time.Minute)
		if err != nil {
			return rerunFailedMsg(err.Error())
		}
		note := "rerunning " + run.Name + " as " + nr.Name
		if c, err := fleur.Connect(nr, "fleur-tui"); err == nil {
			return switchMsg{run: nr, client: c, note: note}
		}
		evs, err := fleur.ReadEvents(nr.EventsFile()) // it finished already
		if err != nil {
			return rerunFailedMsg("cannot read the rerun's events: " + err.Error())
		}
		return switchMsg{run: nr, st: state.Fold(evs), note: note}
	}
}

func tick() tea.Cmd {
	return tea.Tick(time.Second, func(t time.Time) tea.Msg { return tickMsg(t) })
}

// Init starts the event stream (live) and the clock.
func (m Model) Init() tea.Cmd {
	if m.client != nil {
		return tea.Batch(waitEvent(m.client), tick(), tea.RequestBackgroundColor)
	}
	return tea.Batch(tick(), tea.RequestBackgroundColor)
}

// selected is the selected task; for a group header, the task most worth
// a look among those shown: failed, else running, ..., else the newest.
func (m Model) selected() *state.Task {
	rows := m.rows()
	if len(rows) == 0 {
		return nil
	}
	r := rows[m.cursor(rows)]
	if r.t != nil {
		return r.t
	}
	var best *state.Task
	for _, t := range r.g.Tasks {
		if !m.shows(r.g, t) {
			continue
		}
		if best == nil || state.StatusRank(t.Status) < state.StatusRank(best.Status) ||
			state.StatusRank(t.Status) == state.StatusRank(best.Status) && t.Start > best.Start {
			best = t
		}
	}
	return best
}

// Update handles keys, mouse, events, the clock and file reads.
func (m Model) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	next, cmd := m.update(msg)
	nm := next.(Model)
	nm.taskTop, _ = nm.window(nm.rows(), nm.layout().taskRows) // keep the view where it is
	if k := nm.detailKey(); k != nm.shownKey {                 // another task or tab: from the top (or end), and read it
		nm.shownKey, nm.scroll = k, 0
		cmd = tea.Batch(cmd, nm.loadDetail())
	}
	return nm, cmd
}

func (m Model) update(msg tea.Msg) (tea.Model, tea.Cmd) {
	switch msg := msg.(type) {
	case tea.BackgroundColorMsg:
		m.light = !msg.IsDark()
		applyTheme(!m.light, !m.plain)
	case tea.ColorProfileMsg:
		m.plain = !richProfile(msg.Profile)
		applyTheme(!m.light, !m.plain)
	case tea.WindowSizeMsg:
		m.width, m.height = msg.Width, msg.Height
	case tea.KeyPressMsg:
		key := msg.String()
		if m.confirm != "" {
			what := m.confirm
			m.confirm = ""
			switch {
			case key == "y" && what == "cancel" && m.client != nil:
				return m, m.cancel()
			case what == "leave" && key == "c" && m.live():
				return m, m.cancel()
			case what == "leave" && (key == "q" || key == "ctrl+c"):
				return m, tea.Quit
			case key == "y" && what == "rerun" && m.canRerun():
				m.rerunning = true
				m.status = "starting the rerun…"
				return m, m.rerun()
			}
			m.status = ""
			return m, nil
		}
		if key == "ctrl+c" {
			if m.live() && m.run.ID == m.started {
				m.confirm = "leave"
				m.status = "still running: c cancel it · q leave it running · any other key: stay"
				return m, nil
			}
			return m, tea.Quit
		}
		if m.picking {
			return m.pickerKey(key)
		}
		if m.searching {
			switch key {
			case "enter":
				m.searching = false
			case "esc":
				m.searching, m.query = false, ""
			case "backspace":
				if r := []rune(m.query); len(r) > 0 {
					m.query = string(r[:len(r)-1])
				}
			default:
				if msg.Text != "" {
					m.query += msg.Text
				}
			}
			m.selKey, m.selIdx = "", 0 // the list changed: start at its top
			return m, m.loadDetail()
		}
		m.free = false // keys move the selection: the list follows it
		rows := m.rows()
		i := m.cursor(rows)
		var cur row
		if len(rows) > 0 {
			cur = rows[i]
		}
		switch key {
		case "q":
			return m, tea.Quit
		case "down", "j":
			m.selectRow(rows, i+1)
		case "up", "k":
			m.selectRow(rows, i-1)
		case "pgdown", "ctrl+d":
			m.selectRow(rows, min(len(rows)-1, i+10))
		case "pgup", "ctrl+u":
			m.selectRow(rows, max(0, i-10))
		case "home", "g":
			m.selectRow(rows, 0)
		case "end", "G":
			m.selectRow(rows, len(rows)-1)
		case "enter", "space", "tab":
			if cur.g != nil && cur.g.Fold() {
				open := !m.isOpen(cur.g)
				m.open[cur.g.Key] = open
				if !open { // fold onto the header
					m.selKey = "g:" + cur.g.Key
				}
			}
		case "right", "l":
			if cur.t == nil && cur.g != nil {
				m.open[cur.g.Key] = true
			}
		case "left", "h":
			if cur.g != nil && cur.g.Fold() {
				m.open[cur.g.Key] = false
				m.selKey = "g:" + cur.g.Key
			}
		case "+", "=":
			m.setOpen(true)
		case "-":
			m.setOpen(false)
		case "f":
			m.filter = (m.filter + 1) % len(filters)
		case "t":
			m.bySample = !m.bySample
			m.selKey, m.selIdx = "", 0
		case "/":
			m.searching = true
		case "b", "backspace":
			m.goBack()
		case "1", "2", "3", "4", "5", "6":
			m.tab = int(key[0] - '1')
		case "esc":
			m.query = ""
		case "c":
			if m.live() {
				m.confirm = "cancel"
				m.status = "cancel this run? (y/n)"
			}
			return m, nil
		case "o":
			m.picking, m.status = true, ""
			return m, m.loadRuns()
		case "r":
			if m.canRerun() {
				m.confirm, m.rerunFrom = "rerun", ""
				m.status = "rerun " + m.st.Run.Name + ", reusing its finished tasks? (y/n)"
			}
			return m, nil
		case "R":
			if t := m.selected(); t != nil && m.canRerun() {
				m.confirm, m.rerunFrom = "rerun", state.StepKey(t.Label)
				m.status = "rerun " + m.st.Run.Name + " from step " + m.rerunFrom +
					" (that step runs again; the rest is reused if unchanged)? (y/n)"
			}
			return m, nil
		}
		return m, m.loadDetail()
	case tea.MouseClickMsg:
		if mm := msg.Mouse(); mm.Button == tea.MouseLeft && m.picking {
			return m.pickerClick(mm.Y)
		}
		if mm := msg.Mouse(); mm.Button == tea.MouseLeft && m.confirm == "" {
			m.click(mm.X, mm.Y)
			return m, m.loadDetail()
		}
	case tea.MouseWheelMsg:
		if m.picking {
			if msg.Mouse().Button == tea.MouseWheelDown {
				m.pick = min(m.pick+1, max(0, len(m.runs)-1))
			} else if msg.Mouse().Button == tea.MouseWheelUp {
				m.pick = max(m.pick-1, 0)
			}
			return m, nil
		}
		switch mm := msg.Mouse(); mm.Button {
		case tea.MouseWheelDown:
			m.wheel(mm.Y, 3)
		case tea.MouseWheelUp:
			m.wheel(mm.Y, -3)
		}
	case eventMsg:
		if msg.c != m.client {
			return m, nil // from the run shown before a rerun
		}
		m.st.Apply(msg.ev)
		return m, waitEvent(m.client)
	case switchMsg:
		if m.client != nil {
			m.client.Close()
		}
		nm := New(msg.run, msg.client, msg.st)
		nm.width, nm.height, nm.now = m.width, m.height, m.now
		nm.filter, nm.bySample = m.filter, m.bySample
		nm.status, nm.started = msg.note, m.started
		if msg.client != nil {
			return nm, tea.Batch(waitEvent(msg.client), nm.loadDetail())
		}
		return nm, nm.loadDetail()
	case runsMsg:
		if msg.err != nil {
			m.status = msg.err.Error()
		}
		keep := m.run.ID // the run selected before a refresh, else the one shown
		if m.pick < len(msg.runs) && len(m.runs) > 0 && m.pick < len(m.runs) {
			keep = m.runs[m.pick].ID
		}
		m.runs, m.runDepth, m.pick = msg.runs, msg.depth, 0
		for i, r := range m.runs {
			if r.ID == keep {
				m.pick = i
			}
		}
	case rerunFailedMsg:
		m.rerunning = false
		m.status = string(msg)
	case closedMsg:
		if msg.c != m.client {
			return m, nil
		}
		m.disconnected = true
		if m.st.Run.Status == "running" {
			m.status = "connection lost"
		}
	case tickMsg:
		m.now = time.Time(msg)
		cmds := []tea.Cmd{tick()}
		cmds = append(cmds, m.loadDetail())
		if m.picking { // runs start and end: keep the list current
			cmds = append(cmds, m.loadRuns())
		}
		return m, tea.Batch(cmds...)
	case fileMsg:
		m.text, m.missing, m.textFor = msg.text, msg.missing, msg.key
	case statusMsg:
		m.status = string(msg)
	}
	return m, nil
}

// ---------------------------------------------------------------------------
// Rendering
// ---------------------------------------------------------------------------

var (
	statusIcon = map[string]string{
		"running": "●", "submitted": "○", "queued": "◌", "succeeded": "✓", "done": "✓",
		"cached": "↺", "skipped": "–", "waiting": "◌", "failed": "✗", "cancelled": "⊘", "retried": "↻",
		"pending": "·",
	}
)

func dur(ms int64) string {
	if ms <= 0 {
		return ""
	}
	d := time.Duration(ms) * time.Millisecond
	switch {
	case d < time.Second:
		return fmt.Sprintf("%dms", d.Milliseconds())
	case d < time.Minute:
		return fmt.Sprintf("%.1fs", d.Seconds())
	default:
		return d.Truncate(time.Second).String()
	}
}

// clock is now, but never before the latest event (it ticks once a second;
// a step that started since would show no time).
func (m Model) clock() int64 { return max(m.now.UnixMilli(), m.st.Updated) }

func (m Model) elapsed(start, end int64) string {
	if start == 0 {
		return ""
	}
	if end == 0 {
		end = m.clock()
		if m.st.Run.End > 0 { // the run is over: what was cut off stopped with it
			end = m.st.Run.End
		}
	}
	return dur(end - start)
}

func trunc(s string, n int) string {
	if n <= 1 {
		return ""
	}
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n-1]) + "…"
}

func (m Model) header() string {
	r := m.st.Run
	name := r.Name
	if name == "" {
		name = m.run.Name
	}
	mode := "live"
	if m.modeLabel != "" {
		mode = m.modeLabel
	} else if m.client == nil {
		mode = "replay"
	} else if m.disconnected {
		mode = "ended"
	}
	status := r.Status
	if status == "" {
		status = "starting"
	}
	line1 := title.Render("✿ fleur") + "  " + bold.Render(name) + "  " +
		colored(status, statusIcon[status]+" "+status) + "  " + dim.Render(mode)
	stepsDone, stepsTotal := m.st.StepProgress()
	parts, whole := overall(m.st)
	pct := 0
	if whole > 0 {
		pct = 100 * (parts["done"] + parts["skipped"]) / whole
	}
	counts := fmt.Sprintf("%s %3d%%  ", bar(headerBarW, whole, parts), pct) + fmt.Sprintf("steps %d/%d · tasks %d executed, %d cached", stepsDone, stepsTotal,
		m.st.Executed, m.st.Cached)
	if m.st.Failed > 0 {
		counts += colored("failed", fmt.Sprintf(", %d failed", m.st.Failed))
	}
	if m.st.Retries > 0 {
		counts += fmt.Sprintf(", %d retried", m.st.Retries)
	}
	clock := m.elapsed(r.Start, r.End)
	if ms, least, ok := m.st.Eta(m.clock()); ok {
		more := ""
		if least { // steps to come that nothing is known about yet
			more = "+"
		}
		clock += " · ~" + state.EtaText(ms) + more + " left"
	}
	line2 := counts + dim.Render("  ·  "+clock+"  ·  "+r.Executor)
	out := line1 + "\n" + line2
	if r.Error != "" {
		out += "\n" + colored("failed", trunc(r.Error, m.width-2))
	}
	return out
}

// padR fits styled text to exactly w cells, left-aligned.
func padR(s string, w int) string {
	if w <= 0 {
		return ""
	}
	s = truncANSI(s, w)
	return s + strings.Repeat(" ", max(0, w-lipgloss.Width(s)))
}

// padL fits styled text to exactly w cells, right-aligned.
func padL(s string, w int) string {
	if w <= 0 {
		return ""
	}
	s = truncANSI(s, w)
	return strings.Repeat(" ", max(0, w-lipgloss.Width(s))) + s
}

// fit makes a pane body exactly n lines of at most w cells, so panes keep
// their size whatever they show (and long lines never wrap).
func fit(s string, n, w int) string {
	lines := strings.Split(s, "\n")
	if len(lines) > n {
		lines = lines[:n]
	}
	for i, l := range lines {
		lines[i] = truncANSI(l, w)
	}
	for len(lines) < n {
		lines = append(lines, "")
	}
	return strings.Join(lines, "\n")
}

// scrollNote is a pane title's "rows 1–20 of 140" when not everything fits.
func scrollNote(start, end, n int) string {
	if end-start >= n {
		return ""
	}
	return dim.Render(fmt.Sprintf("   %d–%d of %d · scroll for more", start+1, end, n))
}

const (
	headerBarW = 24
	stepBarW   = 16
)

// stepLines are the steps pane's rows, one per step group, in aligned
// columns: path, progress, elapsed, time left, then counts by status ("3 running",
// "33 waiting", ...), each status in its own slot. Widths are taken over
// all steps, so scrolling does not shift the columns.
func (m Model) stepLines(width int) []string {
	type stepRow struct {
		status, path, bar, prog, elapsed, eta string
		counts                                map[string]int
	}
	breakdown := []string{"running", "waiting", "failed", "skipped", "cancelled"}
	var rows []stepRow
	pathW, progW, elW, barW, etaW := 0, 0, 0, 0, 0
	etas := m.st.Etas(m.clock())
	slotW := map[string]int{}
	// a step of a scattered sub-workflow runs once per scatter job: one row
	// per step, with its runs counted ("per_sample/qc 31/40 · 8 running")
	for _, g := range m.st.StepGroups() {
		r := stepRow{status: g.Status(), path: g.Key}
		if parts, n := g.Progress(); n > 1 {
			r.bar = bar(stepBarW, n, parts)
			barW = stepBarW
			if m.st.Run.Status == "running" { // reserved, so nothing moves when one appears
				etaW = len("~1h10m left")
			}
		}
		if e, ok := etas[g.Key]; ok {
			r.eta = "~" + state.EtaText(e) + " left"
		}
		if r.status != "pending" {
			r.elapsed = m.elapsed(g.Start, g.End)
		}
		if r.status == "pending" { // not started: no runs to show
		} else if !g.Grouped() {
			st := g.Steps[0]
			r.status, r.path = st.Status, st.Path
			if st.ScatterN > 0 {
				r.prog = fmt.Sprintf("%d/%d", st.ScatterDone, st.ScatterN)
			}
		} else {
			total := max(g.Total, len(g.Steps))
			ended := len(g.Steps) - g.ByStatus["running"] - g.ByStatus["waiting"]
			r.prog = fmt.Sprintf("%d/%d", ended, total)
			r.counts = g.ByStatus
			for _, st := range breakdown {
				if n := g.ByStatus[st]; n > 0 {
					slotW[st] = max(slotW[st], len(fmt.Sprintf("%d %s", n, st)))
				}
			}
		}
		pathW = max(pathW, lipgloss.Width(r.path))
		progW = max(progW, len(r.prog))
		elW = max(elW, len(r.elapsed))
		rows = append(rows, r)
	}
	if width < 80 { // narrow: the numbers say it
		barW, etaW = 0, 0
	}
	extra := 0
	if barW > 0 {
		extra += 2 + barW
	}
	if etaW > 0 {
		extra += 2 + etaW
	}
	pathW = min(pathW, max(12, width-2-progW-elW-4-extra)) // the path wins over the counts
	var out []string
	for _, r := range rows {
		if r.status == "pending" { // upcoming: dimmed, no columns
			out = append(out, dim.Render(statusIcon["pending"]+" "+r.path))
			continue
		}
		line := colored(r.status, statusIcon[r.status]) + " " + padR(r.path, pathW)
		if barW > 0 {
			line += "  " + padR(r.bar, barW)
		}
		line += "  " + padL(r.prog, progW) + "  " + dim.Render(padL(r.elapsed, elW))
		if etaW > 0 {
			line += "  " + dim.Render(padR(r.eta, etaW))
		}
		var slots []string
		for _, st := range breakdown {
			if slotW[st] == 0 {
				continue
			}
			text := ""
			if n := r.counts[st]; n > 0 {
				text = fmt.Sprintf("%d %s", n, st)
			}
			slots = append(slots, colored(st, padR(text, slotW[st])))
		}
		if len(slots) > 0 {
			line += "   " + strings.Join(slots, "  ")
		}
		out = append(out, line)
	}
	return out
}

// stepWindow is the range of steps shown in `rows` lines.
func (m Model) stepWindow(n, rows int) (start, end int) {
	start = max(0, min(m.stepTop, n-rows))
	return start, min(n, start+rows)
}

func (m Model) steps(width, rows int) string {
	lines := m.stepLines(width)
	start, end := m.stepWindow(len(lines), rows)
	t := head.Render("Steps") + scrollNote(start, end, len(lines))
	if len(lines) == 0 {
		return t + "\n" + dim.Render("(no workflow steps)")
	}
	return t + "\n" + strings.Join(lines[start:end], "\n")
}

var chainIcons = map[string]string{"pending": "·", "done": "✓", "skipped": "–", "running": "●",
	"waiting": "◌", "failed": "✗", "cancelled": "⊘"}

// cellText is one step of a sample's chain: "✓ qc", "◌ call 1/3".
func cellText(c state.StepCell) string {
	p := chainIcons[c.Status] + " " + c.Name
	if c.ScatterN > 0 && c.Status != "done" {
		p += fmt.Sprintf(" %d/%d", c.Done, c.ScatterN)
	}
	return p
}

// chainView renders a sample's steps: "✓ qc  – trim  ● align  ◌ call 1/3  · merge",
// each step in its column of `cols` (a step the sample lacks leaves its
// column blank), so the steps line up from sample to sample.
func chainView(chain []state.StepCell, cols []slot, plain bool) string {
	byName := map[string]state.StepCell{}
	for _, c := range chain {
		byName[c.Name] = c
	}
	var parts []string
	for _, col := range cols {
		c, ok := byName[col.status]
		if !ok {
			parts = append(parts, strings.Repeat(" ", col.w))
			continue
		}
		p := padR(cellText(c), col.w)
		switch {
		case plain:
		case c.Status == "pending":
			p = dim.Render(p)
		default:
			p = colored(c.Status, p)
		}
		parts = append(parts, p)
	}
	return strings.TrimRight(strings.Join(parts, "  "), " ")
}

// truncANSI cuts styled text to n visible cells.
func truncANSI(s string, n int) string {
	if lipgloss.Width(s) <= n {
		return s
	}
	return ansi.Truncate(s, max(0, n-1), "…")
}

// summaryStatuses are the statuses a group header counts, in order.
var summaryStatuses = []string{"failed", "running", "submitted", "queued", "retried", "cancelled", "succeeded", "cached"}

// groupCols aligns the step group headers shown: their names padded to
// the longest, then one slot per status any of them counts, as wide as its
// widest count, so the counts line up down the list.
type groupCols struct {
	name  int
	slots []slot
	steps []slot // by sample: one column per step (slot.status = step name)
}

type slot struct {
	status string
	w      int
}

func groupColumns(rows []row) groupCols {
	var gc groupCols
	widths := map[string]int{}
	stepW := map[string]int{}
	for _, r := range rows {
		if r.t == nil && r.g.Chain != nil {
			for _, c := range r.g.Chain {
				if _, seen := stepW[c.Name]; !seen {
					gc.steps = append(gc.steps, slot{c.Name, 0})
				}
				stepW[c.Name] = max(stepW[c.Name], lipgloss.Width(cellText(c)))
			}
			continue
		}
		if r.t != nil || !r.g.Fold() {
			continue
		}
		gc.name = max(gc.name, lipgloss.Width(r.g.Name))
		for _, st := range summaryStatuses {
			if n := r.g.Count[st]; n > 0 {
				widths[st] = max(widths[st], lipgloss.Width(fmt.Sprintf("%s %d", statusIcon[st], n)))
			}
		}
	}
	for i := range gc.steps {
		gc.steps[i].w = stepW[gc.steps[i].status]
	}
	for _, st := range summaryStatuses {
		if w := widths[st]; w > 0 {
			gc.slots = append(gc.slots, slot{st, w})
		}
	}
	return gc
}

// groupSummary counts a group's tasks by status in the aligned slots:
// "✗ 1  ● 8   ◌ 12  ✓ 579" (a status with no tasks leaves its slot blank).
func groupSummary(g *state.TaskGroup, gc groupCols, plain bool) string {
	var parts []string
	for _, sl := range gc.slots {
		p := ""
		if n := g.Count[sl.status]; n > 0 {
			p = fmt.Sprintf("%s %d", statusIcon[sl.status], n)
		}
		p = padR(p, sl.w)
		if !plain {
			p = colored(sl.status, p)
		}
		parts = append(parts, p)
	}
	return strings.TrimRight(strings.Join(parts, "  "), " ")
}

// Rows of the tasks pane above the list: title, toolbar, column header.
const tasksChrome = 3

// window is the range of rows shown when the list has `height` lines
// (including the column header). The view stays where it was (taskTop)
// and, unless the user scrolled it away with the wheel, moves just enough
// to keep the selection in view.
func (m Model) window(rows []row, height int) (start, end int) {
	visible := max(1, height-1)
	start = m.taskTop
	if !m.free {
		cur := m.cursor(rows)
		if cur < start {
			start = cur
		}
		if cur >= start+visible {
			start = cur - visible + 1
		}
	}
	start = max(0, min(start, len(rows)-visible))
	return start, min(len(rows), start+visible)
}

// hit is a clickable span of a line.
type hit struct {
	x0, x1 int // [x0, x1) in cells from the pane's left edge
	act    func(m *Model)
}

// spans builds a line from pieces, some clickable.
type spans struct {
	b    strings.Builder
	hits []hit
}

func (s *spans) add(text string, act func(m *Model)) {
	x := lipgloss.Width(s.b.String())
	s.b.WriteString(text)
	if act != nil {
		s.hits = append(s.hits, hit{x, x + lipgloss.Width(text), act})
	}
}

const searchW = 20 // the search box's text width

// toolbar is the line under the Tasks title: the search box, the grouping
// and the status filter, all clickable (hits gives where).
func (m Model) toolbar() (string, []hit) {
	var s spans
	// search box
	text := m.query
	if m.searching {
		text += "█"
	}
	field := ""
	if text == "" {
		field = dim.Render(fmt.Sprintf("%-*s", searchW, "type to search…"))
	} else {
		r := []rune(text)
		if len(r) > searchW {
			r = r[len(r)-searchW:]
		}
		field = fmt.Sprintf("%-*s", searchW, string(r))
	}
	brk := dim
	if m.searching {
		brk = title
	}
	s.add("Search "+brk.Render("[")+field+brk.Render("]"), func(m *Model) { m.searching = true })
	if m.query != "" {
		s.add(" ✕", func(m *Model) { m.query, m.searching = "", false; m.selKey, m.selIdx = "", 0 })
	} else {
		s.add("  ", nil)
	}
	s.add("   by", nil)
	s.add(option("step", !m.bySample), func(m *Model) { m.setBySample(false) })
	s.add(option("sample", m.bySample), func(m *Model) { m.setBySample(true) })
	s.add("   show", nil)
	for i, f := range filters {
		s.add(option(f.name, m.filter == i), func(m *Model) { m.filter = i })
	}
	return s.b.String(), s.hits
}

// option is a toolbar choice: highlighted when chosen.
func option(label string, on bool) string {
	if on {
		return pill.Render(" " + label + " ")
	}
	return dim.Render(" " + label + " ")
}

// button is a clickable action.
func button(label string) string {
	return buttonSty.Render(label)
}

// setOpen folds (false) or unfolds (true) every task group.
func (m *Model) setOpen(open bool) {
	cur := row{}
	if rows := m.rows(); len(rows) > 0 {
		cur = rows[m.cursor(rows)]
	}
	for _, g := range m.groups() {
		m.open[g.Key] = open
	}
	if !open && cur.g != nil && cur.g.Fold() {
		m.selKey = "g:" + cur.g.Key // fold onto the header
	}
}

// showStep lists the tasks of step `key` (by step, unfolded, selected).
func (m *Model) showStep(key string) {
	m.setBySample(false)
	m.open[key] = true
	rows := m.rows()
	for i, r := range rows {
		if r.g.Key == key {
			m.selectRow(rows, i)
			return
		}
	}
	m.status = "no tasks shown for " + key
}

func (m *Model) setBySample(on bool) {
	if m.bySample != on {
		m.bySample = on
		m.selKey, m.selIdx = "", 0
	}
}

// layout is where the panes go. Their sizes depend only on the terminal
// size (and the workflow's step count), never on what they show, so the
// screen does not jump as tasks come and go; each pane scrolls instead.
type layout struct {
	w, inner   int
	stepRows   int // steps shown
	stepsTop   int // screen line of the steps pane's top border
	tasksTop   int // ... of the tasks pane
	taskRows   int // lines for the list (column header + rows)
	detailTop  int // ... of the stderr pane
	detailRows int // stderr lines shown
}

const headerH = 3 // run name, counts, error

func (m Model) layout() layout {
	w := max(40, m.width)
	l := layout{w: w, inner: w - 4, stepsTop: headerH}
	avail := max(16, m.height) - headerH - 1 - 3*2 // header, footer, borders (with the titles)
	_, total := m.st.StepProgress()
	n := max(1, len(m.st.StepGroups()), total)
	l.stepRows = max(1, min(n, avail/3))
	rest := avail - l.stepRows
	tasksBody := rest * 2 / 3
	l.taskRows = max(2, tasksBody-1) // toolbar
	l.detailRows = max(1, rest-tasksBody)
	l.tasksTop = l.stepsTop + l.stepRows + 2
	l.detailTop = l.tasksTop + l.taskRows + 3
	return l
}

// Task list columns. The label column takes what the others leave.
const (
	statusW = 10
	exitW   = 4
	timeW   = 8
	cpuW    = 5
	memW    = 7
)

type cols struct{ label, tag int }

func (m Model) columns(width int) cols {
	tag := 0
	for _, t := range m.st.Tasks {
		tag = max(tag, lipgloss.Width(t.Tag))
	}
	if tag > 0 {
		tag = min(max(tag, 3), 20)
	}
	fixed := 2 + 1 + statusW + 1 + exitW + 1 + timeW + 1 + cpuW + 1 + memW
	if tag > 0 {
		fixed += 1 + tag
	}
	return cols{label: max(12, width-fixed), tag: tag}
}

// cells joins the columns right of the label: tag, status, exit, time, cpu, mem.
func (c cols) cells(tag, status, exit, time, cpu, mem string) string {
	out := ""
	if c.tag > 0 {
		out += " " + padR(tag, c.tag)
	}
	return out + " " + padR(status, statusW) + " " + padL(exit, exitW) + " " + padL(time, timeW) +
		" " + padL(cpu, cpuW) + " " + padL(mem, memW)
}

// metrics: a task's time (measured, else elapsed), CPU use (% of one core,
// from GNU time: user+sys over wall) and peak memory.
func (m Model) metrics(t *state.Task) (time, cpu, mem string) {
	if u := t.Usage; u != nil {
		time = dur(int64(u.WallSecs * 1000))
		if u.WallSecs > 0 {
			cpu = fmt.Sprintf("%.0f%%", 100*(u.UserSecs+u.SysSecs)/u.WallSecs)
		}
		mem = memStr(u.MaxRSSKiB)
		return
	}
	return m.elapsed(t.Start, t.End), "", ""
}

func memStr(kib int64) string {
	switch {
	case kib <= 0:
		return ""
	case kib < 1024*1024:
		return fmt.Sprintf("%dM", (kib+1023)/1024)
	default:
		return fmt.Sprintf("%.1fG", float64(kib)/(1024*1024))
	}
}

// groupMetrics are a group's columns: tasks ended/total, the time from its
// first start to its last end (or now), mean CPU and the highest peak memory.
func (m Model) groupMetrics(g *state.TaskGroup) (prog, span, cpu, mem string) {
	ended := len(g.Tasks) - g.Count["running"] - g.Count["submitted"] - g.Count["queued"]
	prog = fmt.Sprintf("%d/%d", ended, len(g.Tasks))
	var start, end int64
	active := false
	var cpuSum float64
	var cpuN int
	var rss int64
	for _, t := range g.Tasks {
		if t.Start > 0 && (start == 0 || t.Start < start) {
			start = t.Start
		}
		if t.End == 0 && t.Start > 0 {
			active = true
		}
		end = max(end, t.End)
		if u := t.Usage; u != nil {
			if u.WallSecs > 0 {
				cpuSum += 100 * (u.UserSecs + u.SysSecs) / u.WallSecs
				cpuN++
			}
			rss = max(rss, u.MaxRSSKiB)
		}
	}
	if active {
		end = 0
	}
	if cpuN > 0 {
		cpu = fmt.Sprintf("%.0f%%", cpuSum/float64(cpuN))
	}
	return prog, m.elapsed(start, end), cpu, memStr(rss)
}

// columnHeader names the columns; the label column also holds a toggle
// that unfolds every group, or folds them all once all are unfolded.
func (m Model) columnHeader(c cols) (string, []hit) {
	var s spans
	s.add(dim.Render(padR("  task", 2+6)), nil)
	foldable, allOpen := false, true
	for _, g := range m.groups() {
		if g.Fold() {
			foldable = true
			allOpen = allOpen && m.isOpen(g)
		}
	}
	lw := 6
	if foldable {
		// the arrow and "fold" keep their places as the toggle flips:
		// "▾ unfold all" / "▸   fold all"
		arrow, word, open := "▾", "unfold", true
		if allOpen {
			arrow, word, open = "▸", "fold", false
		}
		label := arrow + " " + padL(word, len("unfold"))
		if c.label >= 20 {
			label += " all"
		}
		s.add(button(label), func(m *Model) { m.setOpen(open) })
		lw += lipgloss.Width(label)
	}
	s.add(strings.Repeat(" ", max(0, c.label-lw)), nil)
	s.add(dim.Render(c.cells("tag", "status", "exit", "time", "cpu", "mem")), nil)
	return s.b.String(), s.hits
}

// click handles a left click at screen cell (x, y): steps (show their
// tasks), toolbar controls and buttons, task rows (select; a group header
// also folds/unfolds). A click outside the search box ends typing in it.
func (m *Model) click(x, y int) {
	l := m.layout()
	m.searching = false
	m.free = false
	col := x - 2 // inside the box border and padding
	switch {
	case y < l.stepsTop:
	case y < l.tasksTop: // the steps pane: show that step's tasks
		gs := m.st.StepGroups()
		start, end := m.stepWindow(len(gs), l.stepRows)
		if k := start + y - l.stepsTop - 1; k >= start && k < end {
			m.showStep(gs[k].Key)
		}
	case y < l.detailTop:
		line := y - l.tasksTop // 0: the border, with the title
		var hits []hit
		switch line {
		case 1:
			_, hits = m.toolbar()
		case 2:
			_, hits = m.columnHeader(m.columns(l.inner))
		}
		for _, h := range hits {
			if col >= h.x0 && col < h.x1 {
				h.act(m)
				return
			}
		}
		rows := m.rows()
		start, end := m.window(rows, l.taskRows)
		i := line - tasksChrome
		if i < 0 || i >= end-start {
			return
		}
		m.selectRow(rows, start+i)
		if r := rows[start+i]; r.t == nil { // a group header: fold or unfold
			m.open[r.g.Key] = !m.isOpen(r.g)
		}
	default: // the detail pane: its tabs, and links in the overview
		t := m.selected()
		if y == l.detailTop { // the tabs are the title, one cell further in
			_, hits := m.tabBar(t)
			for _, h := range hits {
				if col-1 >= h.x0 && col-1 < h.x1 {
					h.act(m)
					return
				}
			}
			return
		}
		if t != nil {
			_, start, _, links := m.detailView(t, l.inner, l.detailRows)
			if wd, ok := links[start+y-l.detailTop-1]; ok {
				m.jumpTo(wd)
			}
		}
	}
}

// wheel scrolls the pane under the pointer by `d` lines.
func (m *Model) wheel(y, d int) {
	l := m.layout()
	switch {
	case y < l.stepsTop:
	case y < l.tasksTop:
		n := len(m.st.StepGroups())
		m.stepTop = max(0, min(m.stepTop+d, n-l.stepRows))
	case y < l.detailTop:
		rows := m.rows()
		start, _ := m.window(rows, l.taskRows)
		m.taskTop, m.free = start+d, true
	default:
		if t := m.selected(); t != nil && tabs[m.curTab(t)].tail {
			d = -d // logs scroll back from their end
		}
		m.scroll = max(0, m.scroll+d)
	}
}

func (m Model) tasks(width, height int) string {
	var b strings.Builder
	rows := m.rows()
	start, end := m.window(rows, height)
	title := head.Render("Tasks")
	if n := len(m.st.TaskOrder); n > 0 {
		title += dim.Render(fmt.Sprintf("  %d", n))
	}
	b.WriteString(title + scrollNote(start, end, len(rows)) + "\n")
	bar, _ := m.toolbar()
	b.WriteString(bar + "\n")
	if len(rows) == 0 {
		if len(m.st.TaskOrder) == 0 {
			b.WriteString(dim.Render("(no tasks yet)"))
		} else {
			what := filters[m.filter].name + " tasks"
			if m.query != "" {
				what += " matching " + strconv.Quote(m.query)
			}
			b.WriteString(dim.Render("(no " + what + ")"))
		}
		return b.String()
	}
	c := m.columns(width)
	hdr, _ := m.columnHeader(c)
	b.WriteString(hdr + "\n")
	cur := m.cursor(rows)
	gc := groupColumns(rows)
	for i := start; i < end; i++ {
		sel := i == cur
		b.WriteString(m.rowView(rows[i], c, gc, width, sel) + "\n")
	}
	return strings.TrimRight(b.String(), "\n")
}

// rowView renders one row of the task list (selected: highlighted).
func (m Model) rowView(r row, c cols, gc groupCols, width int, sel bool) string {
	if r.t != nil {
		t := r.t
		exit := ""
		if t.Exit != nil {
			exit = fmt.Sprint(*t.Exit)
		}
		tm, cpu, mem := m.metrics(t)
		indent := strings.Repeat("  ", r.depth)
		if sel {
			return selSty.Render(indent + statusIcon[t.Status] + " " + padR(t.Label, c.label-len(indent)) +
				c.cells(t.Tag, t.Status, exit, tm, cpu, mem))
		}
		// colour where it says something: finished tasks stay quiet
		label, status := t.Label, dim.Render(t.Status)
		switch t.Status {
		case "succeeded", "cached", "cancelled":
			exit = dim.Render(exit)
		case "failed":
			label, status, exit = colored("failed", label), colored("failed", t.Status), colored("failed", exit)
		default:
			status = colored(t.Status, t.Status)
		}
		return indent + colored(t.Status, statusIcon[t.Status]) + " " + padR(label, c.label-len(indent)) +
			c.cells(dim.Render(t.Tag), status, exit, dim.Render(tm), dim.Render(cpu), dim.Render(mem))
	}
	g := r.g
	arrow := "▸"
	if m.isOpen(g) {
		arrow = "▾"
	}
	st := g.Status()
	icon := colored(st, statusIcon[st])
	if sel {
		icon = statusIcon[st]
	}
	prog, span, cpu, mem := m.groupMetrics(g)
	if !sel {
		span, cpu, mem = dim.Render(span), dim.Render(cpu), dim.Render(mem)
	}
	var line string
	if g.Chain != nil { // by sample: name, then the sample's steps across
		nameW := min(c.label, 28)
		chainW := width - 2 - nameW - 1 - (1 + timeW + 1 + cpuW + 1 + memW)
		name := fmt.Sprintf("%s %s (%d)", arrow, g.Name, len(g.Tasks))
		if !sel {
			name = bold.Render(name)
		}
		line = icon + " " + padR(name, nameW) + " " + padR(chainView(g.Chain, gc.steps, sel), chainW) +
			" " + padL(span, timeW) + " " + padL(cpu, cpuW) + " " + padL(mem, memW)
	} else {
		// names padded to the longest so the counts align (names win over counts when narrow)
		name := arrow + " " + padR(g.Name, min(gc.name, max(12, c.label-4)))
		if !sel {
			name = bold.Render(name)
		}
		label := name + "  " + groupSummary(g, gc, sel)
		status := prog
		if !sel {
			status = colored(st, prog)
		}
		line = icon + " " + padR(label, c.label) + c.cells("", status, "", span, cpu, mem)
	}
	if sel {
		return selSty.Render(line)
	}
	return line
}

// View renders the screen.
func (m Model) View() tea.View {
	l := m.layout()
	w, inner := l.w, l.inner
	header := fit(m.header(), headerH, w)
	steps := pane(m.steps(inner, l.stepRows), w, l.stepRows)
	tasks := pane(m.tasks(inner, l.taskRows), w, 1+l.taskRows)
	detail := pane(m.detailPane(inner, l.detailRows), w, l.detailRows)
	help := "↑/↓ select · enter fold · / search · f show · t group · 1-6 tab"
	if (m.client != nil && !m.disconnected || m.modeLabel == "live") && m.st.Run.Status == "running" {
		help += " · c cancel run"
	}
	if m.canRerun() {
		help += " · r rerun · R from step"
	}
	help += " · o runs · q quit"
	footer := dim.Render(help)
	if m.picking {
		footer = dim.Render("↑/↓ select · enter or click open · esc back · q quit")
	}
	if m.searching {
		footer = dim.Render("typing a search · enter or click elsewhere to keep it · esc to clear it")
	}
	if m.status != "" {
		footer = bold.Render(m.status) + "  " + footer
	}
	body := []string{header, steps, tasks, detail}
	if m.picking {
		body = []string{header, pane(m.pickerView(inner), w, 1+m.pickerRows())}
	}
	v := tea.NewView(lipgloss.JoinVertical(lipgloss.Left, append(body, truncANSI(footer, w))...))
	v.AltScreen = true
	v.MouseMode = tea.MouseModeCellMotion
	v.WindowTitle = "fleur · " + m.run.Name
	return v
}
