// Package ui is the Bubble Tea model of the cockpit: a header with the run's
// status and counts, the steps with scatter progress, a task table, and the
// selected task's stderr.
package ui

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	tea "charm.land/bubbletea/v2"
	"charm.land/lipgloss/v2"
	"github.com/charmbracelet/x/ansi"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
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
	stderr        string          // tail of the selected task's stderr
	stderrFor     string          // the work dir it belongs to
	width, height int
	confirmCancel bool
	disconnected  bool
	status        string // a transient message for the footer
	now           time.Time
	modeLabel     string // overrides the header's live/replay label (snapshots)
}

// New is the model for `run`: live through `client`, or (client nil) a
// replay of the already-folded state `st`.
func New(run fleur.Run, client *fleur.Client, st *state.State) Model {
	if st == nil {
		st = state.New()
	}
	return Model{run: run, client: client, st: st, now: time.Now(), width: 100, height: 30,
		open: map[string]bool{}}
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
	eventMsg  fleur.Event
	closedMsg struct{}
	tickMsg   time.Time
	stderrMsg struct{ workdir, text string }
	statusMsg string
)

func waitEvent(c *fleur.Client) tea.Cmd {
	return func() tea.Msg {
		ev, ok := <-c.Events()
		if !ok {
			return closedMsg{}
		}
		return eventMsg(ev)
	}
}

func tick() tea.Cmd {
	return tea.Tick(time.Second, func(t time.Time) tea.Msg { return tickMsg(t) })
}

// stderrTail reads the last 4 KiB of a task's stderr: through the socket
// for a live run, from disk for a replay.
func (m Model) stderrTail(workdir string) tea.Cmd {
	c := m.client
	live := c != nil && !m.disconnected
	return func() tea.Msg {
		path := filepath.Join(workdir, ".command.err")
		if live {
			r, err := c.Read(path, -4096, 4096)
			if err != nil {
				return stderrMsg{workdir, ""}
			}
			return stderrMsg{workdir, r.Data}
		}
		b, err := os.ReadFile(path)
		if err != nil {
			return stderrMsg{workdir, ""}
		}
		if len(b) > 4096 {
			b = b[len(b)-4096:]
		}
		return stderrMsg{workdir, string(b)}
	}
}

// Init starts the event stream (live) and the clock.
func (m Model) Init() tea.Cmd {
	if m.client != nil {
		return tea.Batch(waitEvent(m.client), tick())
	}
	return tick()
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

// Update handles keys, events, the clock and file reads.
func (m Model) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	switch msg := msg.(type) {
	case tea.WindowSizeMsg:
		m.width, m.height = msg.Width, msg.Height
	case tea.KeyPressMsg:
		key := msg.String()
		if m.confirmCancel {
			m.confirmCancel = false
			if key == "y" && m.client != nil {
				c := m.client
				return m, func() tea.Msg {
					if err := c.Cancel(); err != nil {
						return statusMsg("cancel failed: " + err.Error())
					}
					return statusMsg("cancelling…")
				}
			}
			m.status = ""
			return m, nil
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
			if t := m.selected(); t != nil {
				return m, m.stderrTail(t.Workdir)
			}
			return m, nil
		}
		rows := m.rows()
		i := m.cursor(rows)
		var cur row
		if len(rows) > 0 {
			cur = rows[i]
		}
		switch key {
		case "q", "ctrl+c":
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
			for _, g := range m.groups() {
				m.open[g.Key] = true
			}
		case "-":
			for _, g := range m.groups() {
				m.open[g.Key] = false
			}
			if cur.g != nil && cur.g.Fold() {
				m.selKey = "g:" + cur.g.Key
			}
		case "f":
			m.filter = (m.filter + 1) % len(filters)
		case "t":
			m.bySample = !m.bySample
			m.selKey, m.selIdx = "", 0
		case "/":
			m.searching = true
		case "esc":
			m.query = ""
		case "c":
			if m.client != nil && !m.disconnected && m.st.Run.Status == "running" {
				m.confirmCancel = true
				m.status = "cancel this run? (y/n)"
			}
			return m, nil
		}
		if t := m.selected(); t != nil {
			return m, m.stderrTail(t.Workdir)
		}
	case tea.MouseClickMsg:
		if mm := msg.Mouse(); mm.Button == tea.MouseLeft && !m.confirmCancel {
			m.click(mm.X, mm.Y)
			if t := m.selected(); t != nil {
				return m, m.stderrTail(t.Workdir)
			}
		}
	case tea.MouseWheelMsg:
		rows := m.rows()
		i := m.cursor(rows)
		switch msg.Mouse().Button {
		case tea.MouseWheelDown:
			m.selectRow(rows, min(len(rows)-1, i+3))
		case tea.MouseWheelUp:
			m.selectRow(rows, max(0, i-3))
		}
		if t := m.selected(); t != nil {
			return m, m.stderrTail(t.Workdir)
		}
	case eventMsg:
		m.st.Apply(fleur.Event(msg))
		return m, waitEvent(m.client)
	case closedMsg:
		m.disconnected = true
		if m.st.Run.Status == "running" {
			m.status = "connection lost"
		}
	case tickMsg:
		m.now = time.Time(msg)
		cmds := []tea.Cmd{tick()}
		if t := m.selected(); t != nil {
			cmds = append(cmds, m.stderrTail(t.Workdir))
		}
		return m, tea.Batch(cmds...)
	case stderrMsg:
		m.stderr, m.stderrFor = msg.text, msg.workdir
	case statusMsg:
		m.status = string(msg)
	}
	return m, nil
}

// ---------------------------------------------------------------------------
// Rendering
// ---------------------------------------------------------------------------

var (
	bold   = lipgloss.NewStyle().Bold(true)
	dim    = lipgloss.NewStyle().Faint(true)
	title  = lipgloss.NewStyle().Bold(true).Foreground(lipgloss.Color("5"))
	head   = lipgloss.NewStyle().Bold(true).Underline(true)
	selSty = lipgloss.NewStyle().Reverse(true)
	box    = lipgloss.NewStyle().Border(lipgloss.RoundedBorder()).BorderForeground(lipgloss.Color("8")).Padding(0, 1)

	statusColor = map[string]string{
		"running": "3", "submitted": "3", "queued": "4", "waiting": "4", "succeeded": "2", "done": "2",
		"cached": "6", "skipped": "8", "failed": "1", "cancelled": "8", "retried": "5",
	}
	statusIcon = map[string]string{
		"running": "●", "submitted": "○", "queued": "◌", "succeeded": "✓", "done": "✓",
		"cached": "↺", "skipped": "–", "waiting": "◌", "failed": "✗", "cancelled": "⊘", "retried": "↻",
	}
)

func colored(status, s string) string {
	return lipgloss.NewStyle().Foreground(lipgloss.Color(statusColor[status])).Render(s)
}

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

func (m Model) elapsed(start, end int64) string {
	if start == 0 {
		return ""
	}
	if end == 0 {
		end = m.now.UnixMilli()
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
	line1 := title.Render("fleur") + "  " + bold.Render(name) + "  " +
		colored(status, statusIcon[status]+" "+status) + "  " + dim.Render(mode)
	stepsDone, stepsTotal := m.st.StepProgress()
	counts := fmt.Sprintf("steps %d/%d · tasks %d executed, %d cached", stepsDone, stepsTotal,
		m.st.Executed, m.st.Cached)
	if m.st.Failed > 0 {
		counts += colored("failed", fmt.Sprintf(", %d failed", m.st.Failed))
	}
	if m.st.Retries > 0 {
		counts += fmt.Sprintf(", %d retried", m.st.Retries)
	}
	line2 := counts + dim.Render(fmt.Sprintf("  ·  %s  ·  %s", m.elapsed(r.Start, r.End), r.Executor))
	out := line1 + "\n" + line2
	if r.Error != "" {
		out += "\n" + colored("failed", trunc(r.Error, m.width-2))
	}
	return out
}

func (m Model) steps(width int) string {
	var b strings.Builder
	b.WriteString(head.Render("Steps") + "\n")
	if len(m.st.StepOrder) == 0 {
		b.WriteString(dim.Render("(no workflow steps)"))
	}
	// a step of a scattered sub-workflow runs once per scatter job: one row
	// per step, with its runs counted ("per_sample/qc 31/40 · 8 running")
	for _, g := range m.st.StepGroups() {
		status, path, prog := g.Status(), g.Key, ""
		if !g.Grouped() {
			s := g.Steps[0]
			status, path = s.Status, s.Path
			if s.ScatterN > 0 {
				prog = fmt.Sprintf(" %d/%d", s.ScatterDone, s.ScatterN)
			}
		} else {
			total := max(g.Total, len(g.Steps))
			ended := len(g.Steps) - g.ByStatus["running"] - g.ByStatus["waiting"]
			prog = fmt.Sprintf(" %d/%d", ended, total)
			for _, st := range []string{"running", "waiting", "failed", "skipped", "cancelled"} {
				if n := g.ByStatus[st]; n > 0 {
					prog += fmt.Sprintf(" · %d %s", n, st)
				}
			}
		}
		line := fmt.Sprintf("%s %s%s %s", statusIcon[status], trunc(path, width-16), prog,
			dim.Render(m.elapsed(g.Start, g.End)))
		b.WriteString(colored(status, statusIcon[status]) + line[len(statusIcon[status]):] + "\n")
	}
	return strings.TrimRight(b.String(), "\n")
}

// chainView renders a sample's steps: "✓ qc  – trim  ● align  ◌ call 1/3  · merge".
func chainView(chain []state.StepCell, plain bool) string {
	icons := map[string]string{"pending": "·", "done": "✓", "skipped": "–", "running": "●",
		"waiting": "◌", "failed": "✗", "cancelled": "⊘"}
	var parts []string
	for _, c := range chain {
		p := icons[c.Status] + " " + c.Name
		if c.ScatterN > 0 && c.Status != "done" {
			p += fmt.Sprintf(" %d/%d", c.Done, c.ScatterN)
		}
		switch {
		case plain:
		case c.Status == "pending":
			p = dim.Render(p)
		default:
			p = colored(c.Status, p)
		}
		parts = append(parts, p)
	}
	return strings.Join(parts, "  ")
}

// truncANSI cuts styled text to n visible cells.
func truncANSI(s string, n int) string {
	if lipgloss.Width(s) <= n {
		return s
	}
	return ansi.Truncate(s, max(0, n-1), "…")
}

// groupSummary counts a group's tasks by status: "✗ 1  ● 8  ◌ 12  ✓ 579".
func groupSummary(g *state.TaskGroup, plain bool) string {
	var parts []string
	for _, st := range []string{"failed", "running", "submitted", "queued", "retried", "cancelled", "succeeded", "cached"} {
		n := g.Count[st]
		if n == 0 {
			continue
		}
		p := fmt.Sprintf("%s %d", statusIcon[st], n)
		if !plain {
			p = colored(st, p)
		}
		parts = append(parts, p)
	}
	return strings.Join(parts, "  ")
}

// Rows of the tasks pane above the list: title, toolbar, column header.
const tasksChrome = 3

// window is the range of rows shown when the list has `height` lines
// (including the column header), keeping the selection in view.
func (m Model) window(rows []row, height int) (start, end int) {
	visible := max(1, height-1)
	cur := m.cursor(rows)
	if cur >= visible {
		start = cur - visible + 1
	}
	return start, min(len(rows), start+visible)
}

// hit is a clickable span of the toolbar.
type hit struct {
	x0, x1 int // [x0, x1) in cells from the pane's left edge
	act    func(m *Model)
}

const searchW = 20 // the search box's text width

// toolbar is the line under the Tasks title: the search box, the grouping
// and the status filter, all clickable (hits gives where).
func (m Model) toolbar() (string, []hit) {
	var b strings.Builder
	var hits []hit
	add := func(s string, act func(m *Model)) {
		x := lipgloss.Width(b.String())
		b.WriteString(s)
		if act != nil {
			hits = append(hits, hit{x, x + lipgloss.Width(s), act})
		}
	}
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
	add("Search "+brk.Render("[")+field+brk.Render("]"), func(m *Model) { m.searching = true })
	if m.query != "" {
		add(" ✕", func(m *Model) { m.query, m.searching = "", false; m.selKey, m.selIdx = "", 0 })
	} else {
		add("  ", nil)
	}
	option := func(label string, on bool, act func(m *Model)) {
		if on {
			add(selSty.Render(" "+label+" "), act)
		} else {
			add(dim.Render(" "+label+" "), act)
		}
	}
	add("   by", nil)
	option("step", !m.bySample, func(m *Model) { m.setBySample(false) })
	option("sample", m.bySample, func(m *Model) { m.setBySample(true) })
	add("   show", nil)
	for i, f := range filters {
		option(f.name, m.filter == i, func(m *Model) { m.filter = i })
	}
	return b.String(), hits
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

// layout is where the panes go for the current size.
type layout struct {
	header, steps string
	w, inner      int
	tasksTop      int // screen line of the tasks pane's top border
	taskRows      int // lines for the list (column header + rows)
}

func (m Model) layout() layout {
	w := max(40, m.width)
	l := layout{w: w, inner: w - 4, header: m.header()}
	l.steps = box.Width(w).Render(m.steps(l.inner))
	l.tasksTop = lipgloss.Height(l.header) + lipgloss.Height(l.steps)
	free := max(6, m.height-l.tasksTop-2)
	l.taskRows = max(3, free*3/5-4) // the task list gets more room than stderr
	return l
}

// click handles a left click at screen cell (x, y): toolbar controls, task
// rows (select; a group header also folds/unfolds). A click outside the
// search box ends typing in it.
func (m *Model) click(x, y int) {
	l := m.layout()
	line, col := y-l.tasksTop-1, x-2 // inside the box border and padding
	m.searching = false
	if y < l.tasksTop { // the steps pane: show that step's tasks
		if k := y - lipgloss.Height(l.header) - 2; k >= 0 {
			if gs := m.st.StepGroups(); k < len(gs) {
				m.showStep(gs[k].Key)
			}
		}
		return
	}
	if line == 1 {
		_, hits := m.toolbar()
		for _, h := range hits {
			if col >= h.x0 && col < h.x1 {
				h.act(m)
				return
			}
		}
		return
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
}

func (m Model) tasks(width, height int) string {
	var b strings.Builder
	title := head.Render("Tasks")
	if n := len(m.st.TaskOrder); n > 0 {
		title += dim.Render(fmt.Sprintf("  %d", n))
	}
	b.WriteString(title + "\n")
	bar, _ := m.toolbar()
	b.WriteString(truncANSI(bar, width) + "\n")
	rows := m.rows()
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
	labelW := max(10, width-38)
	b.WriteString(dim.Render(fmt.Sprintf("  %-*s %-10s %4s %8s %8s", labelW, "task", "status", "exit",
		"wall", "peak mem")) + "\n")
	start, end := m.window(rows, height)
	cur := m.cursor(rows)
	visible := end - start
	for i := start; i < end; i++ {
		r := rows[i]
		var line string
		if r.t == nil {
			g := r.g
			arrow := "▸"
			if m.isOpen(g) {
				arrow = "▾"
			}
			st := g.Status()
			if g.Chain != nil { // by sample: name, then the sample's steps
				nameW := min(labelW, 28)
				name := trunc(fmt.Sprintf("%s %s (%d)", arrow, g.Name, len(g.Tasks)), nameW)
				chain := chainView(g.Chain, i == cur)
				chain = truncANSI(chain, width-nameW-3)
				if i == cur {
					line = selSty.Render(fmt.Sprintf("%s %-*s ", statusIcon[st], nameW, name)) + chain
				} else {
					line = colored(st, statusIcon[st]) + " " + bold.Render(fmt.Sprintf("%-*s", nameW, name)) + " " + chain
				}
				b.WriteString(line + "\n")
				continue
			}
			name := trunc(fmt.Sprintf("%s %s (%d)", arrow, g.Name, len(g.Tasks)), labelW)
			if i == cur {
				line = selSty.Render(fmt.Sprintf("%s %-*s %s", statusIcon[st], labelW, name,
					groupSummary(g, true)))
			} else {
				line = colored(st, statusIcon[st]) + " " + bold.Render(fmt.Sprintf("%-*s", labelW, name)) +
					" " + groupSummary(g, false)
			}
		} else {
			t := r.t
			exit, wall, rss := "", "", ""
			if t.Exit != nil {
				exit = fmt.Sprint(*t.Exit)
			}
			if t.Usage != nil {
				wall = fmt.Sprintf("%.1fs", t.Usage.WallSecs)
				rss = fmt.Sprintf("%dM", t.Usage.MaxRSSKiB/1024)
			} else {
				wall = m.elapsed(t.Start, t.End)
			}
			indent := strings.Repeat("  ", r.depth)
			nameW := labelW - len(indent)
			line = fmt.Sprintf("%s%s %-*s %-10s %4s %8s %8s", indent, statusIcon[t.Status], nameW,
				trunc(t.Name(), nameW), t.Status, exit, wall, rss)
			if i == cur {
				line = selSty.Render(line)
			} else {
				line = colored(t.Status, line)
			}
		}
		b.WriteString(line + "\n")
	}
	if len(rows) > visible || start > 0 {
		b.WriteString(dim.Render(fmt.Sprintf("%d–%d of %d rows", start+1, end, len(rows))))
	}
	return strings.TrimRight(b.String(), "\n")
}

func (m Model) stderrPane(width, rows int) string {
	t := m.selected()
	if t == nil {
		return head.Render("stderr")
	}
	text := ""
	if m.stderrFor == t.Workdir {
		text = m.stderr
	}
	lines := strings.Split(strings.TrimRight(text, "\n"), "\n")
	if len(lines) > rows {
		lines = lines[len(lines)-rows:]
	}
	for i, l := range lines {
		lines[i] = trunc(l, width)
	}
	body := strings.Join(lines, "\n")
	if strings.TrimSpace(body) == "" {
		body = dim.Render("(empty)")
	}
	return head.Render("stderr · "+t.Name()) + "  " + dim.Render(trunc(t.Workdir, width-len(t.Name())-12)) + "\n" + body
}

// View renders the screen.
func (m Model) View() tea.View {
	l := m.layout()
	w, inner, header, steps := l.w, l.inner, l.header, l.steps
	tasks := box.Width(w).Render(m.tasks(inner, l.taskRows))
	errRows := max(2, m.height-l.tasksTop-lipgloss.Height(tasks)-4)
	stderr := box.Width(w).Render(m.stderrPane(inner, errRows))
	help := "click to select/fold · ↑/↓ · enter fold · / search · f show · t by step/sample"
	if (m.client != nil && !m.disconnected || m.modeLabel == "live") && m.st.Run.Status == "running" {
		help += " · c cancel run"
	}
	help += " · q quit"
	footer := dim.Render(help)
	if m.searching {
		footer = dim.Render("typing a search · enter or click elsewhere to keep it · esc to clear it")
	}
	if m.status != "" {
		footer = bold.Render(m.status) + "  " + footer
	}
	v := tea.NewView(lipgloss.JoinVertical(lipgloss.Left, header, steps, tasks, stderr, footer))
	v.AltScreen = true
	v.MouseMode = tea.MouseModeCellMotion
	v.WindowTitle = "fleur · " + m.run.Name
	return v
}
