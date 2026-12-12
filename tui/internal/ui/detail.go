package ui

import (
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"

	tea "charm.land/bubbletea/v2"
	"charm.land/lipgloss/v2"
	"github.com/charmbracelet/x/ansi"

	"github.com/dfornika/fleur/tui/internal/state"
)

// The detail pane shows the selected task in tabs: an overview, its work
// dir's command and logs, and a listing of the work dir.
var tabs = []struct {
	name string
	file string // the work-dir file shown ("" = rendered from state/disk)
	tail bool   // show the end (logs) rather than the start
}{
	{"overview", "", false},
	{"command", ".command.sh", false},
	{"stdout", ".command.out", true},
	{"stderr", ".command.err", true},
	{"log", ".command.log", true},
	{"files", "", false},
}

const readMax = 64 * 1024 // bytes read of a file shown in a tab

// curTab is the tab shown for task t: the one the user picked, else stderr
// for a failed task and the overview for the others.
func (m Model) curTab(t *state.Task) int {
	if m.tab >= 0 {
		return m.tab
	}
	if t != nil && t.Status == "failed" {
		return 3
	}
	return 0
}

// detailKey names what the detail pane shows: the task and the tab.
func (m Model) detailKey() string {
	t := m.selected()
	if t == nil {
		return ""
	}
	return t.Workdir + "|" + tabs[m.curTab(t)].name
}

// fileMsg is the text read for a tab (key as detailKey).
type fileMsg struct{ key, text, missing string }

// loadDetail reads what the current tab shows: a work-dir file (through the
// socket for a live run, from disk for a replay) or the work-dir listing.
func (m Model) loadDetail() tea.Cmd {
	t := m.selected()
	if t == nil {
		return nil
	}
	tab := tabs[m.curTab(t)]
	key := m.detailKey()
	switch {
	case tab.name == "files":
		wd := t.Workdir
		return func() tea.Msg { return listing(key, wd) }
	case tab.file == "":
		return nil
	}
	path := filepath.Join(t.Workdir, tab.file)
	c := m.client
	live := c != nil && !m.disconnected
	return func() tea.Msg {
		if live {
			off := int64(0)
			if tab.tail {
				off = -readMax
			}
			r, err := c.Read(path, off, readMax)
			if err != nil {
				return fileMsg{key: key, missing: "(no " + tab.file + " yet)"}
			}
			return fileMsg{key: key, text: r.Data}
		}
		b, err := os.ReadFile(path)
		if err != nil {
			return fileMsg{key: key, missing: "(no " + tab.file + ")"}
		}
		if len(b) > readMax {
			if tab.tail {
				b = b[len(b)-readMax:]
			} else {
				b = b[:readMax]
			}
		}
		return fileMsg{key: key, text: string(b)}
	}
}

// listing lists a task's work dir: its own files, then out/ (two levels).
// The control socket is a Unix socket, so the work dir is on this machine.
func listing(key, wd string) tea.Msg {
	var lines []string
	n := 0
	err := filepath.WalkDir(wd, func(p string, d fs.DirEntry, err error) error {
		if err != nil || p == wd {
			return nil
		}
		rel, _ := filepath.Rel(wd, p)
		depth := strings.Count(rel, string(filepath.Separator))
		if d.IsDir() && depth >= 2 {
			return filepath.SkipDir
		}
		if n++; n > 500 {
			return filepath.SkipAll
		}
		name, size := filepath.Base(rel), ""
		if d.IsDir() {
			name += "/"
		} else if info, err := d.Info(); err == nil {
			size = sizeStr(info.Size())
		}
		lines = append(lines, fmt.Sprintf("%-48s %8s", strings.Repeat("  ", depth)+name, size))
		return nil
	})
	if err != nil {
		return fileMsg{key: key, missing: "(cannot list " + wd + ")"}
	}
	return fileMsg{key: key, text: strings.Join(lines, "\n")}
}

func sizeStr(b int64) string {
	switch {
	case b < 1024:
		return fmt.Sprintf("%dB", b)
	case b < 1024*1024:
		return fmt.Sprintf("%.1fK", float64(b)/1024)
	case b < 1024*1024*1024:
		return fmt.Sprintf("%.1fM", float64(b)/(1024*1024))
	default:
		return fmt.Sprintf("%.1fG", float64(b)/(1024*1024*1024))
	}
}

// tabBar is the pane's first line: the tabs (clickable), then the task.
func (m Model) tabBar(t *state.Task) (string, []hit) {
	var s spans
	cur := m.curTab(t)
	if len(m.back) > 0 {
		s.add(button("← back")+"  ", func(m *Model) { m.goBack() })
	}
	for i, tb := range tabs {
		s.add(option(tb.name, i == cur), func(m *Model) { m.tab = i })
	}
	if t != nil {
		s.add("   "+bold.Render(t.Name()), nil)
	}
	return s.b.String(), s.hits
}

// overview is the selected task at a glance.
//
// Each input made by another task of the run links to it ("↳ from
// per_sample/1/trim"), each output to its first reader; links maps a line
// to the work dir of the task it opens.
func (m Model) overview(t *state.Task, width int) (out []string, links map[int]string) {
	links = map[int]string{}
	link := func(prefix string, to *state.Task, more int) {
		v := dim.Render("↳ "+prefix+" ") + linkSty.Render(to.Name())
		if more > 0 {
			v += dim.Render(fmt.Sprintf(" +%d more", more))
		}
		links[len(out)] = to.Workdir
		out = append(out, dim.Render(fmt.Sprintf("%-9s", ""))+truncANSI(v, max(10, width-9)))
	}
	const keyW = 9
	row := func(k, v string) { // wrapped lines stay in the value column
		for i, l := range strings.Split(ansi.Hardwrap(v, max(10, width-keyW), true), "\n") {
			if i > 0 {
				k = ""
			}
			out = append(out, dim.Render(fmt.Sprintf("%-*s", keyW, k))+l)
		}
	}
	st := colored(t.Status, statusIcon[t.Status]+" "+t.Status)
	if t.Exit != nil {
		st += fmt.Sprintf(" · exit %d", *t.Exit)
	}
	switch {
	case t.MaxAttempts > 0:
		st += fmt.Sprintf(" · attempt %d of %d", max(1, t.Attempt), t.MaxAttempts)
	case t.Attempt > 1:
		st += fmt.Sprintf(" · attempt %d", t.Attempt)
	}
	switch {
	case t.TimedOut:
		st += " · timed out"
	case t.Reason != "":
		st += " · " + t.Reason
	}
	row("status", st)
	tm, cpu, mem := m.metrics(t)
	var use []string
	for _, p := range [][2]string{{"time", tm}, {"cpu", cpu}, {"peak mem", mem}} {
		if p[1] != "" {
			use = append(use, p[0]+" "+p[1])
		}
	}
	if len(use) > 0 {
		row("usage", strings.Join(use, " · "))
	}
	if r := t.Resources; r != nil {
		var ask []string
		if r.Cores > 0 {
			unit := " cores"
			if r.Cores == 1 {
				unit = " core"
			}
			ask = append(ask, fmt.Sprintf("%g", r.Cores)+unit)
		}
		if r.RAM > 0 {
			ask = append(ask, memStr(r.RAM*1024)+" RAM")
		}
		if r.TimeLimit > 0 {
			ask = append(ask, "time limit "+dur(r.TimeLimit*1000))
		}
		if len(ask) > 0 {
			row("asked", strings.Join(ask, " · "))
		}
	}
	if t.JobID != "" {
		row("job", t.JobID)
	}
	row("work dir", t.Workdir)
	files := func(k string, fs []state.File, input bool) {
		if len(fs) == 0 {
			row(k, dim.Render("–"))
			return
		}
		pw := 0
		for _, f := range fs {
			pw = max(pw, lipgloss.Width(f.Param))
		}
		sort.SliceStable(fs, func(i, j int) bool { return fs[i].Param < fs[j].Param })
		for i, f := range fs {
			size, path := "", f.Path
			if f.Class == "Directory" {
				path += "/"
			} else if f.Size > 0 {
				size = sizeStr(f.Size)
			}
			v := fmt.Sprintf("%-*s  %s  %s", pw, f.Param, dim.Render(fmt.Sprintf("%6s", size)), path)
			if i == 0 {
				row(k, v)
			} else {
				row("", v)
			}
			if input {
				if p := m.st.Producer(f.Path); p != nil && p != t {
					link("from", p, 0)
				}
			} else if cs := m.st.Consumers(f.Path); len(cs) > 0 {
				link("read by", cs[0], len(cs)-1)
			}
		}
	}
	files("inputs", append([]state.File(nil), t.Inputs...), true)
	if t.Status == "succeeded" || t.Status == "cached" || len(t.Outputs) > 0 {
		files("outputs", append([]state.File(nil), t.Outputs...), false)
	}
	return out, links
}

var linkSty = lipgloss.NewStyle().Foreground(lipgloss.Color("4")).Underline(true)

// jumpTo selects the task in work dir `wd` (from a link), remembering the
// current selection for back: its group unfolds, and a filter or search
// that would hide it is cleared.
func (m *Model) jumpTo(wd string) {
	t := m.st.Tasks[wd]
	if t == nil {
		return
	}
	m.back = append(m.back, m.selKey)
	m.free = false
	for _, g := range m.groups() {
		for _, gt := range g.Tasks {
			if gt == t {
				m.open[g.Key] = true
				if !m.shows(g, t) {
					m.filter, m.query = 0, ""
				}
			}
		}
	}
	m.selKey = "t:" + wd
}

// goBack returns to the selection before the last jump.
func (m *Model) goBack() {
	if n := len(m.back); n > 0 {
		m.selKey, m.back = m.back[n-1], m.back[:n-1]
		m.free = false
	}
}

// detailPane renders the tabs and the current tab's content, `rows` lines
// of it, scrolled by m.scroll (from the end for logs, from the start for
// the others).
func (m Model) detailPane(width, rows int) string {
	t := m.selected()
	bar, _ := m.tabBar(t)
	if t == nil {
		return bar + "\n" + dim.Render("(no task selected)")
	}
	lines, start, end, _ := m.detailView(t, width, rows)
	if start > 0 || end < len(lines) {
		bar += dim.Render(fmt.Sprintf("   %d–%d of %d · scroll", start+1, end, len(lines)))
	}
	shown := lines[start:end]
	for i, l := range shown {
		shown[i] = truncANSI(l, width)
	}
	return bar + "\n" + strings.Join(shown, "\n")
}

// detailView is the current tab's content as lines, the range shown in
// `rows` lines, and the overview's links (by line).
func (m Model) detailView(t *state.Task, width, rows int) (lines []string, start, end int, links map[int]string) {
	tab := tabs[m.curTab(t)]
	switch {
	case tab.name == "overview":
		lines, links = m.overview(t, width)
	case m.textFor != m.detailKey():
		lines = []string{dim.Render("…")}
	case m.missing != "":
		lines = []string{dim.Render(m.missing)}
	default:
		text := strings.ReplaceAll(strings.TrimRight(m.text, "\n"), "\t", "    ")
		if strings.TrimSpace(text) == "" {
			lines = []string{dim.Render("(empty)")}
		} else {
			lines = strings.Split(text, "\n")
		}
	}
	// wrap long lines (command lines, paths) rather than cut them
	var wrapped []string
	for _, l := range lines {
		wrapped = append(wrapped, strings.Split(ansi.Hardwrap(l, width, true), "\n")...)
	}
	lines = wrapped
	n := len(lines)
	sc := min(m.scroll, max(0, n-rows))
	start = sc
	if tab.tail {
		start = max(0, n-rows-sc)
	}
	return lines, start, min(n, start+rows), links
}
