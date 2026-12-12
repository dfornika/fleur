// Package ui is the Bubble Tea model of the cockpit: a header with the run's
// status and counts, the steps with scatter progress, a task table, and the
// selected task's stderr.
package ui

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	tea "charm.land/bubbletea/v2"
	"charm.land/lipgloss/v2"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
)

// Model is the cockpit's state. Create it with New.
type Model struct {
	run    fleur.Run
	client *fleur.Client // nil when replaying a finished run
	st     *state.State

	sel           int    // selected task (index into st.TaskOrder)
	stderr        string // tail of the selected task's stderr
	stderrFor     string // the work dir it belongs to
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
	return Model{run: run, client: client, st: st, now: time.Now(), width: 100, height: 30}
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

func (m Model) selected() *state.Task {
	if m.sel < 0 || m.sel >= len(m.st.TaskOrder) {
		return nil
	}
	return m.st.Tasks[m.st.TaskOrder[m.sel]]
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
		switch key {
		case "q", "ctrl+c":
			return m, tea.Quit
		case "down", "j":
			if m.sel < len(m.st.TaskOrder)-1 {
				m.sel++
			}
		case "up", "k":
			if m.sel > 0 {
				m.sel--
			}
		case "home", "g":
			m.sel = 0
		case "end", "G":
			m.sel = len(m.st.TaskOrder) - 1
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
	case eventMsg:
		m.st.Apply(fleur.Event(msg))
		cmds := []tea.Cmd{waitEvent(m.client)}
		// follow the newest task until the user moves the selection
		if m.sel == len(m.st.TaskOrder)-2 || len(m.st.TaskOrder) == 1 {
			m.sel = len(m.st.TaskOrder) - 1
		}
		return m, tea.Batch(cmds...)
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

func (m Model) tasks(width, rows int) string {
	var b strings.Builder
	b.WriteString(head.Render("Tasks") + "\n")
	order := m.st.TaskOrder
	if len(order) == 0 {
		b.WriteString(dim.Render("(no tasks yet)"))
		return b.String()
	}
	// a window of `rows` tasks around the selection
	start := 0
	if m.sel >= rows {
		start = m.sel - rows + 1
	}
	end := min(len(order), start+rows)
	labelW := max(10, width-44)
	for i := start; i < end; i++ {
		t := m.st.Tasks[order[i]]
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
		line := fmt.Sprintf("%s %-*s %-10s %4s %8s %6s", statusIcon[t.Status], labelW,
			trunc(t.Name(), labelW), t.Status, exit, wall, rss)
		if i == m.sel {
			b.WriteString(selSty.Render(line) + "\n")
		} else {
			b.WriteString(colored(t.Status, line) + "\n")
		}
	}
	if len(order) > rows {
		b.WriteString(dim.Render(fmt.Sprintf("%d–%d of %d", start+1, end, len(order))))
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
	w := max(40, m.width)
	inner := w - 4 // box border + padding
	header := m.header()
	steps := box.Width(w).Render(m.steps(inner))
	used := lipgloss.Height(header) + lipgloss.Height(steps) + 2
	free := max(6, m.height-used)
	taskRows := max(3, free/2-3)
	tasks := box.Width(w).Render(m.tasks(inner, taskRows))
	errRows := max(2, m.height-used-lipgloss.Height(tasks)-4)
	stderr := box.Width(w).Render(m.stderrPane(inner, errRows))
	help := "↑/↓ select task · q quit"
	if (m.client != nil && !m.disconnected || m.modeLabel == "live") && m.st.Run.Status == "running" {
		help = "↑/↓ select task · c cancel run · q quit"
	}
	footer := dim.Render(help)
	if m.status != "" {
		footer = bold.Render(m.status) + "  " + footer
	}
	v := tea.NewView(lipgloss.JoinVertical(lipgloss.Left, header, steps, tasks, stderr, footer))
	v.AltScreen = true
	v.WindowTitle = "fleur · " + m.run.Name
	return v
}
