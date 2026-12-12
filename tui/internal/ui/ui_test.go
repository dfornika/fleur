package ui

import (
	"regexp"
	"strings"
	"testing"

	tea "charm.land/bubbletea/v2"
	"charm.land/lipgloss/v2"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
)

var ansiRe = regexp.MustCompile(`\x1b\[[0-9;?]*[ -/]*[@-~]`)

func plain(m Model) string { return ansiRe.ReplaceAllString(m.View().Content, "") }

func replayModel(t *testing.T) Model {
	evs, err := fleur.ReadEvents("../state/testdata/read-qc.events.jsonl")
	if err != nil {
		t.Fatal(err)
	}
	m := New(fleur.Run{Name: "test"}, nil, state.Fold(evs))
	next, _ := m.Update(tea.WindowSizeMsg{Width: 100, Height: 40})
	return next.(Model)
}

func TestReplayView(t *testing.T) {
	out := plain(replayModel(t))
	for _, want := range []string{"fleur", "succeeded", "replay", "steps 2/2", "5 executed",
		"stats 4/4", "report", "▸ stats (4)", "✓ 4", "peak mem", "Search [", "type to search", "q quit"} {
		if !strings.Contains(out, want) {
			t.Errorf("view lacks %q:\n%s", want, out)
		}
	}
	if strings.Contains(out, "cancel run") {
		t.Error("a replay offers no cancel")
	}
}

func TestSelection(t *testing.T) {
	m := replayModel(t)
	first := m.selected().Label
	next, _ := m.Update(tea.KeyPressMsg{Code: 'j', Text: "j"})
	m = next.(Model)
	if m.selected().Label == first {
		t.Errorf("j did not move the selection from %s", first)
	}
	next, _ = m.Update(tea.KeyPressMsg{Code: 'k', Text: "k"})
	if next.(Model).selected().Label != first {
		t.Error("k did not move back")
	}
}

func press(m Model, keys ...string) Model {
	for _, k := range keys {
		var msg tea.KeyPressMsg
		switch k {
		case "enter":
			msg = tea.KeyPressMsg{Code: tea.KeyEnter}
		case "left":
			msg = tea.KeyPressMsg{Code: tea.KeyLeft}
		default:
			msg = tea.KeyPressMsg{Code: rune(k[0]), Text: k}
		}
		next, _ := m.Update(msg)
		m = next.(Model)
	}
	return m
}

func TestFolding(t *testing.T) {
	m := replayModel(t)
	if strings.Contains(plain(m), "stats/0") {
		t.Fatal("scattered tasks start folded")
	}
	m = press(m, "enter") // the first row is the stats group
	out := plain(m)
	if !strings.Contains(out, "▾ stats (4)") || !strings.Contains(out, "stats/0") {
		t.Fatalf("enter did not unfold stats:\n%s", out)
	}
	m = press(m, "j", "j")
	if l := m.selected().Label; !strings.HasPrefix(l, "stats/") {
		t.Errorf("selected %s, want a stats task", l)
	}
	m = press(m, "left") // fold back onto the header
	if out := plain(m); strings.Contains(out, "stats/0") || m.selKey != "g:stats" {
		t.Errorf("left did not fold onto the header (sel %s)", m.selKey)
	}
	m = press(m, "+")
	if !strings.Contains(plain(m), "stats/3") {
		t.Error("+ did not unfold everything")
	}
}

func TestFilter(t *testing.T) {
	m := press(replayModel(t), "f") // active: nothing runs in a finished run
	if out := plain(m); m.filter != 1 || !strings.Contains(out, "no active tasks") {
		t.Errorf("active filter:\n%s", out)
	}
	m = press(m, "f", "f") // done: groups unfold while filtering
	if out := plain(m); filters[m.filter].name != "done" || !strings.Contains(out, "stats/0") {
		t.Errorf("done filter:\n%s", out)
	}
}

func typeKeys(m Model, s string) Model {
	for _, r := range s {
		next, _ := m.Update(tea.KeyPressMsg{Code: r, Text: string(r)})
		m = next.(Model)
	}
	return m
}

func TestSearchAndBySample(t *testing.T) {
	m := replayModel(t)
	tag := "stats/2" // the fixture predates tags: search by label
	m = typeKeys(m, "/"+tag)
	out := plain(m)
	if !strings.Contains(out, "["+tag+"█") || !strings.Contains(out, "stats/2") || strings.Contains(out, "stats/1 ") {
		t.Errorf("search %q:\n%s", tag, out)
	}
	next, _ := m.Update(tea.KeyPressMsg{Code: tea.KeyEnter})
	m = next.(Model)
	if m.searching || m.query != tag || m.selected().Label != "stats/2" {
		t.Errorf("enter keeps the search and its match (selected %v)", m.selected())
	}
	next, _ = m.Update(tea.KeyPressMsg{Code: tea.KeyEscape})
	m = next.(Model)
	if m.query != "" || !strings.Contains(plain(m), "▸ stats (4)") {
		t.Error("esc clears the search")
	}
	m = typeKeys(m, "t")
	// one task per scatter job: plain rows, in index order
	if out := plain(m); !m.bySample || !strings.Contains(out, "stats/0") ||
		strings.Index(out, "stats/0") > strings.Index(out, "stats/3") {
		t.Errorf("by sample:\n%s", out)
	}
}

// clickAt clicks screen cell (x, y).
func clickAt(m Model, x, y int) Model {
	next, _ := m.Update(tea.MouseClickMsg{X: x, Y: y, Button: tea.MouseLeft})
	return next.(Model)
}

// clickBar clicks the toolbar control whose text starts at `label`.
func clickBar(t *testing.T, m Model, label string) Model {
	t.Helper()
	l := m.layout()
	bar, _ := m.toolbar()
	x := strings.Index(ansiRe.ReplaceAllString(bar, ""), label)
	if x < 0 {
		t.Fatalf("no %q in the toolbar", label)
	}
	x = lipgloss.Width(ansiRe.ReplaceAllString(bar, "")[:x])
	return clickAt(m, x+2, l.tasksTop+2) // the label's first cell
}

func TestMouse(t *testing.T) {
	m := replayModel(t)
	l := m.layout()
	rowY := func(i int) int { return l.tasksTop + 1 + tasksChrome + i }

	m = clickAt(m, 5, rowY(0)) // the stats group header: unfold
	if !strings.Contains(plain(m), "▾ stats (4)") {
		t.Fatal("clicking a group header unfolds it")
	}
	m = clickAt(m, 10, rowY(3)) // a task under it
	if got := m.selected().Label; !strings.HasPrefix(got, "stats/") || m.selKey == "g:stats" {
		t.Errorf("clicking a task selects it (got %s)", got)
	}
	m = clickAt(m, 5, rowY(0)) // fold again
	if strings.Contains(plain(m), "▾ stats") {
		t.Error("a second click on the header folds it")
	}

	m = clickBar(t, m, "sample")
	if !m.bySample {
		t.Error("clicking 'sample' groups by sample")
	}
	m = clickBar(t, m, "step")
	m = clickBar(t, m, "done")
	if filters[m.filter].name != "done" {
		t.Error("clicking 'done' filters")
	}
	m = clickBar(t, m, "all")

	m = clickBar(t, m, "type to search")
	if !m.searching {
		t.Fatal("clicking the search box focuses it")
	}
	m = typeKeys(m, "stats/1")
	m = clickAt(m, 5, rowY(0)) // clicking away keeps the search
	if m.searching || m.query != "stats/1" || strings.Contains(plain(m), "stats/2") {
		t.Errorf("search kept after clicking away: searching %v query %q", m.searching, m.query)
	}
	m = clickBar(t, m, "✕")
	if m.query != "" {
		t.Error("✕ clears the search")
	}

	m = clickAt(m, 5, lipgloss.Height(l.header)+2) // the first step in the steps pane
	if m.selKey != "g:stats" || !strings.Contains(plain(m), "▾ stats (4)") {
		t.Errorf("clicking a step shows its tasks (selected %s)", m.selKey)
	}

	next, _ := m.Update(tea.MouseWheelMsg{X: 5, Y: rowY(0), Button: tea.MouseWheelDown})
	if next.(Model).cursor(next.(Model).rows()) == 0 {
		t.Error("the wheel moves the selection")
	}
}
