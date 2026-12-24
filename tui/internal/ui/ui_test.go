package ui

import (
	"fmt"
	"github.com/charmbracelet/colorprofile"
	"image/color"
	"maps"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"

	tea "charm.land/bubbletea/v2"
	"charm.land/lipgloss/v2"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
	"github.com/fleur-cwl/fleur/tui/internal/state"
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
		"✓ stats   ━━━━━━━━━━━━━━━━  4/4  295ms", "✓ report                         131ms", "report", "▸ stats", "✓ 4", "4/4", "time", "cpu", "mem", "▾ unfold all", "Search [", "type to search", "q quit"} {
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
	if !strings.Contains(out, "▾ stats") || !strings.Contains(out, "stats/0") {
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
	if m.query != "" || !strings.Contains(plain(m), "▸ stats") {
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
	return clickAt(m, x+2, l.tasksTop+1) // the label's first cell
}

func TestMouse(t *testing.T) {
	m := replayModel(t)
	l := m.layout()
	rowY := func(i int) int { return l.tasksTop + tasksChrome + i }

	m = clickAt(m, 5, rowY(0)) // the stats group header: unfold
	if !strings.Contains(plain(m), "▾ stats") {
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

	m = clickAt(m, 5, l.stepsTop+1) // the first step in the steps pane
	if m.selKey != "g:stats" || !strings.Contains(plain(m), "▾ stats") {
		t.Errorf("clicking a step shows its tasks (selected %s)", m.selKey)
	}

	// fold all / unfold all on the column header line
	// one toggle: unfold all, then (all unfolded) fold all
	m = press(m, "-")
	if out := plain(m); !strings.Contains(out, "unfold all") || strings.Contains(out, "▸   fold all") {
		t.Fatal("with groups folded the toggle offers unfold all")
	}
	m = clickHdr(t, m, "unfold all")
	if out := plain(m); !strings.Contains(out, "stats/3") || !strings.Contains(out, "▸   fold all") {
		t.Error("unfold all shows every task and turns into fold all")
	}
	m = clickHdr(t, m, "fold all")
	if out := plain(m); strings.Contains(out, "stats/0") || !strings.Contains(out, "unfold all") {
		t.Error("fold all hides the tasks and turns back into unfold all")
	}
}

// clickHdr clicks the column header's button `label`.
func clickHdr(t *testing.T, m Model, label string) Model {
	t.Helper()
	l := m.layout()
	h, _ := m.columnHeader(m.columns(l.inner))
	p := ansiRe.ReplaceAllString(h, "")
	x := strings.Index(p, label)
	if x < 0 {
		t.Fatalf("no %q in the column header", label)
	}
	return clickAt(m, lipgloss.Width(p[:x])+2, l.tasksTop+2)
}

func TestFixedLayoutAndScrolling(t *testing.T) {
	m := press(replayModel(t), "+")
	next, _ := m.Update(tea.WindowSizeMsg{Width: 100, Height: 20})
	m = next.(Model)
	lines := func(m Model) int { return strings.Count(plain(m), "\n") + 1 }
	n := lines(m)
	if n != 20 {
		t.Errorf("the screen is %d lines, want 20", n)
	}
	if !strings.Contains(plain(m), "scroll for more") {
		t.Fatalf("a long list says it scrolls:\n%s", plain(m))
	}
	// the wheel scrolls the list without moving the selection
	sel := m.selKey
	l := m.layout()
	next, _ = m.Update(tea.MouseWheelMsg{X: 5, Y: l.tasksTop + 4, Button: tea.MouseWheelDown})
	s := next.(Model)
	if s.taskTop == 0 || s.selKey != sel {
		t.Errorf("wheel: top %d, selection %q (was %q)", s.taskTop, s.selKey, sel)
	}
	// a key brings the selection back into view
	s = press(s, "j")
	if start, _ := s.window(s.rows(), l.taskRows); s.cursor(s.rows()) < start {
		t.Error("moving the selection scrolls it into view")
	}
	// folding changes the list, not the panes (last: models share `open`)
	if f := press(m, "-"); lines(f) != n || f.layout() != m.layout() {
		t.Error("the panes keep their size when the list shrinks")
	}
}

func TestChainColumns(t *testing.T) {
	a := &state.TaskGroup{Key: "s/0", Name: "a", Chain: []state.StepCell{
		{Name: "align", Status: "done"}, {Name: "call", Status: "done"}, {Name: "merge", Status: "pending"}}}
	b := &state.TaskGroup{Key: "s/1", Name: "b", Chain: []state.StepCell{
		{Name: "align", Status: "done"}, {Name: "call", Status: "waiting", Done: 0, ScatterN: 3}, {Name: "merge", Status: "pending"}}}
	gc := groupColumns([]row{{g: a}, {g: b}})
	va := ansiRe.ReplaceAllString(chainView(a.Chain, gc.steps, true), "")
	vb := ansiRe.ReplaceAllString(chainView(b.Chain, gc.steps, true), "")
	if strings.Index(va, "merge") != strings.Index(vb, "merge") || !strings.Contains(vb, "call 0/3") {
		t.Errorf("steps not aligned:\n%s\n%s", va, vb)
	}
}

// failedTaskModel is a model of one failed task whose work dir holds a
// command and some stderr.
func failedTaskModel(t *testing.T) Model {
	wd := t.TempDir()
	os.WriteFile(filepath.Join(wd, ".command.sh"), []byte("#!/bin/bash\nexec tool --flag\n"), 0o644)
	os.WriteFile(filepath.Join(wd, ".command.err"), []byte("line 1\nboom: it broke\n"), 0o644)
	os.MkdirAll(filepath.Join(wd, "out"), 0o755)
	os.WriteFile(filepath.Join(wd, "out", "result.txt"), []byte("x"), 0o644)
	st := state.New()
	for i, ev := range []fleur.Event{
		{Event: "task-start", Data: map[string]any{"step": "align", "workdir": wd, "attempt": 2.0,
			"resources": map[string]any{"cores": 2.0, "ram": 512.0},
			"inputs":    []any{map[string]any{"param": "reads", "class": "File", "path": "/data/s1.fq", "size": 2048.0}}}},
		{Event: "task-running", Data: map[string]any{"workdir": wd}},
		{Event: "task-done", Data: map[string]any{"workdir": wd, "exit": 3.0, "success?": false}},
		{Event: "tool-failed", Data: map[string]any{"workdir": wd, "exit": 3.0, "reason": "oom"}},
	} {
		ev.Seq, ev.T = int64(i+1), int64(1000*(i+1))
		st.Apply(ev)
	}
	m := New(fleur.Run{Name: "t"}, nil, st)
	next, _ := m.Update(tea.WindowSizeMsg{Width: 100, Height: 40})
	return settle(next.(Model))
}

// settle runs the model's pending file reads.
func settle(m Model) Model {
	if cmd := m.loadDetail(); cmd != nil {
		next, _ := m.Update(cmd())
		m = next.(Model)
	}
	return m
}

func TestDetailPane(t *testing.T) {
	m := failedTaskModel(t)
	if out := plain(m); !strings.Contains(out, "boom: it broke") {
		t.Errorf("a failed task opens on its stderr:\n%s", out)
	}
	m = settle(press(m, "1"))
	out := plain(m)
	for _, want := range []string{"✗ failed · exit 3 · attempt 2 · oom", "2 cores · 512M RAM", "work dir",
		"reads", "2.0K", "/data/s1.fq"} {
		if !strings.Contains(out, want) {
			t.Errorf("overview lacks %q:\n%s", want, out)
		}
	}
	// tabs are clickable
	l := m.layout()
	bar, _ := m.tabBar(m.selected())
	p := ansiRe.ReplaceAllString(bar, "")
	x := lipgloss.Width(p[:strings.Index(p, "command")])
	m = settle(clickAt(m, x+3, l.detailTop)) // the title starts a cell further in
	if out := plain(m); !strings.Contains(out, "exec tool --flag") {
		t.Errorf("clicking 'command' shows .command.sh:\n%s", out)
	}
	m = settle(press(m, "6"))
	if out := plain(m); !strings.Contains(out, "out/") || !strings.Contains(out, "result.txt") {
		t.Errorf("files lists the work dir:\n%s", out)
	}
	m = settle(press(m, "3"))
	if out := plain(m); !strings.Contains(out, "(no .command.out)") {
		t.Errorf("a missing file says so:\n%s", out)
	}
}

func TestTraceLinks(t *testing.T) {
	st := state.New()
	out := "/w/trim/out/s1.trim.txt"
	for i, ev := range []fleur.Event{
		{Event: "task-start", Data: map[string]any{"step": "trim", "workdir": "/w/trim"}},
		{Event: "task-done", Data: map[string]any{"workdir": "/w/trim", "exit": 0.0, "success?": true}},
		{Event: "task-outputs", Data: map[string]any{"workdir": "/w/trim",
			"outputs": []any{map[string]any{"param": "out", "class": "File", "path": out, "size": 10.0}}}},
		{Event: "task-start", Data: map[string]any{"step": "align", "workdir": "/w/align",
			"inputs": []any{map[string]any{"param": "reads", "class": "File", "path": out, "size": 10.0}}}},
		{Event: "task-done", Data: map[string]any{"workdir": "/w/align", "exit": 0.0, "success?": true}},
	} {
		ev.Seq, ev.T = int64(i+1), int64(1000*(i+1))
		st.Apply(ev)
	}
	if st.Executed != 2 || st.Producer(out) != st.Tasks["/w/trim"] || len(st.Consumers(out)) != 1 {
		t.Fatalf("state: executed %d, producer %v", st.Executed, st.Producer(out))
	}
	m := New(fleur.Run{Name: "t"}, nil, st)
	next, _ := m.Update(tea.WindowSizeMsg{Width: 100, Height: 40})
	m = next.(Model)
	m.selKey = "t:/w/align"
	if out := plain(m); !strings.Contains(out, "↳ from trim") {
		t.Fatalf("an input links to its producer:\n%s", out)
	}
	// click the link line
	l := m.layout()
	lines, start, _, links := m.detailView(m.selected(), l.inner, l.detailRows)
	y := -1
	for i := range lines {
		if links[i] == "/w/trim" {
			y = l.detailTop + 1 + i - start
		}
	}
	m = clickAt(m, 20, y)
	if m.selected().Label != "trim" || !strings.Contains(plain(m), "↳ read by align") {
		t.Fatalf("the link selects the producer, whose output links to its reader:\n%s", plain(m))
	}
	if !strings.Contains(plain(m), "← back") {
		t.Error("after a jump the tab bar offers back")
	}
	m = press(m, "b")
	if m.selected().Label != "align" || len(m.back) != 0 {
		t.Errorf("back returns to align (selected %s)", m.selected().Label)
	}
}

func TestExecutedCountsSuccesses(t *testing.T) {
	st := state.New()
	for i, ev := range []fleur.Event{
		{Event: "task-start", Data: map[string]any{"step": "a", "workdir": "/w/1", "attempt": 1.0}},
		{Event: "task-done", Data: map[string]any{"workdir": "/w/1", "exit": 75.0, "success?": false}},
		{Event: "task-retry", Data: map[string]any{"workdir": "/w/1", "exit": 75.0, "max-attempts": 3.0}},
		{Event: "task-start", Data: map[string]any{"step": "a", "workdir": "/w/2", "attempt": 2.0}},
		{Event: "task-done", Data: map[string]any{"workdir": "/w/2", "exit": 0.0, "success?": true}},
	} {
		ev.Seq, ev.T = int64(i+1), int64(1000*(i+1))
		st.Apply(ev)
	}
	if st.Executed != 1 || st.Retries != 1 {
		t.Errorf("executed %d, retries %d; want 1 and 1", st.Executed, st.Retries)
	}
}

func TestRerunKeys(t *testing.T) {
	m := replayModel(t)
	if strings.Contains(plain(m), "r rerun") {
		t.Error("a run without a recorded command line offers no rerun")
	}
	m = press(m, "r")
	if m.confirm != "" {
		t.Error("r asked to rerun a run that cannot be rerun")
	}

	m.st.Run.Rerunnable, m.st.Run.Cwd = true, "/somewhere"
	wide, _ := m.Update(tea.WindowSizeMsg{Width: 140, Height: 40})
	if !strings.Contains(plain(wide.(Model)), "r rerun · R from step") {
		t.Errorf("no rerun keys in the footer:\n%s", plain(wide.(Model)))
	}
	m = press(m, "r")
	if m.confirm != "rerun" || m.rerunFrom != "" || !strings.Contains(m.status, "reusing its finished tasks") {
		t.Errorf("r: confirm %q from %q status %q", m.confirm, m.rerunFrom, m.status)
	}
	m = press(m, "n")
	if m.confirm != "" || m.status != "" || m.rerunning {
		t.Error("n did not dismiss the rerun question")
	}
	m = press(m, "R")
	if want := state.StepKey(m.selected().Label); m.confirm != "rerun" || m.rerunFrom != want {
		t.Errorf("R: confirm %q from %q, want from %q", m.confirm, m.rerunFrom, want)
	}

	// the switch to the new run, and events of the old client dropped
	next, _ := m.Update(switchMsg{run: fleur.Run{Name: "second"}, st: m.st, note: "rerunning test as second"})
	m = next.(Model)
	if m.run.Name != "second" || !strings.Contains(m.status, "rerunning test as second") {
		t.Errorf("switch: run %q status %q", m.run.Name, m.status)
	}
	old := &fleur.Client{}
	if next, _ = m.Update(closedMsg{old}); next.(Model).disconnected {
		t.Error("the old run's connection closing marked the new one disconnected")
	}
}

func TestTreeOrder(t *testing.T) {
	runs := []fleur.Run{ // oldest first, as fleur.Runs lists them
		{ID: "a", Name: "a", Start: 1},
		{ID: "b", Name: "b", Start: 2},
		{ID: "a2", Name: "a2", Start: 3, ResumedFrom: "a"},
		{ID: "c", Name: "c", Start: 4, ResumedFrom: "gone"}, // its run was deleted
		{ID: "a3", Name: "a3", Start: 5, ResumedFrom: "a2"},
	}
	rs, depth := treeOrder(runs)
	var got []string
	for i, r := range rs {
		got = append(got, fmt.Sprintf("%s:%d", r.Name, depth[i]))
	}
	if want := "a:0 a2:1 a3:2 c:0 b:0"; strings.Join(got, " ") != want {
		t.Errorf("order %v, want %s", got, want)
	}
}

func TestPicker(t *testing.T) {
	m := replayModel(t)
	m.run = fleur.Run{ID: "b", Name: "b"}
	m = press(m, "o")
	if !m.picking {
		t.Fatal("o did not open the picker")
	}
	rs, depth := treeOrder([]fleur.Run{
		{ID: "a", Name: "first_run", Start: 1, Status: "failed", Executed: 3, Cached: 1},
		{ID: "b", Name: "second_run", Start: 2, ResumedFrom: "a", Status: "succeeded"},
	})
	next, _ := m.Update(runsMsg{runs: rs, depth: depth})
	m = next.(Model)
	if m.pick != 1 {
		t.Errorf("the picker starts on %d, not on the run shown", m.pick)
	}
	out := plain(m)
	for _, want := range []string{"Runs", "✗ first_run", "↻ second_run", "failed", "3 executed, 1 cached",
		"◀ shown", "esc back"} {
		if !strings.Contains(out, want) {
			t.Errorf("picker lacks %q:\n%s", want, out)
		}
	}
	if m = press(m, "enter"); m.picking || m.status != "" {
		t.Errorf("enter on the run shown: picking %v status %q", m.picking, m.status)
	}
	m = press(m, "o")
	next, _ = m.Update(runsMsg{runs: rs, depth: depth})
	m = press(next.(Model), "k")
	var cmd tea.Cmd
	next, cmd = m.Update(tea.KeyPressMsg{Code: tea.KeyEnter})
	if m = next.(Model); m.picking || cmd == nil || !strings.Contains(m.status, "opening first_run") {
		t.Errorf("enter on another run: picking %v status %q", m.picking, m.status)
	}
	m = press(m, "o", "esc")
	if m.picking {
		t.Error("esc did not close the picker")
	}
}

func TestCutOffTimesStopAtRunEnd(t *testing.T) {
	m := replayModel(t)
	m.st.Run.End = 5000
	m.now = time.UnixMilli(100_000_000)
	if got := m.elapsed(1000, 0); got != dur(4000) {
		t.Errorf("an unfinished step of an ended run: %s", got)
	}
}

func TestBarCells(t *testing.T) {
	for _, c := range []struct {
		total  int
		counts map[string]int
		want   map[string]int
	}{
		{4, map[string]int{"done": 4}, map[string]int{"done": 10}},
		{1000, map[string]int{"done": 999}, map[string]int{"done": 9}},                           // not full until done
		{1000, map[string]int{"done": 500, "failed": 1}, map[string]int{"done": 5, "failed": 1}}, // a failure shows
		{10, map[string]int{"done": 2, "running": 3, "waiting": 5}, map[string]int{"done": 2, "running": 3}},
		{0, nil, map[string]int{}},
	} {
		if got := barCells(10, c.total, c.counts); !maps.Equal(got, c.want) {
			t.Errorf("barCells(10, %d, %v) = %v, want %v", c.total, c.counts, got, c.want)
		}
	}
}

func TestThemeFollowsTheTerminal(t *testing.T) {
	defer applyTheme(true, true)
	m := replayModel(t)
	darkView := m.View().Content
	next, _ := m.Update(tea.BackgroundColorMsg{Color: color.White})
	if next.(Model).View().Content == darkView {
		t.Error("a light background changes the colours")
	}
	next, _ = next.Update(tea.ColorProfileMsg{Profile: colorprofile.ANSI})
	if v := next.(Model).View().Content; !strings.Contains(v, "\x1b[7m") {
		t.Error("with few colours the selection is in reverse video")
	}
}

// Lines that move must not look the same to the renderer in their new row,
// or it scrolls part of the screen (see rowPadding).
func TestRowsDifferByPosition(t *testing.T) {
	seen := map[string]bool{}
	for i, l := range strings.Split(pane("t"+strings.Repeat("\nsame", 16), 40, 16), "\n")[1:17] {
		if lipgloss.Width(l) != 40 {
			t.Errorf("row %d is %d cells wide, want 40", i, lipgloss.Width(l))
		}
		if seen[l] {
			t.Errorf("row %d looks like an earlier row", i)
		}
		seen[l] = true
	}
}

func TestCtrlCAsksWhenTheRunWasStartedHere(t *testing.T) {
	quits := func(m Model, key tea.KeyPressMsg) (Model, bool) {
		next, cmd := m.Update(key)
		if cmd == nil {
			return next.(Model), false
		}
		msgs := []tea.Msg{cmd()}
		if b, ok := msgs[0].(tea.BatchMsg); ok {
			msgs = nil
			for _, c := range b {
				msgs = append(msgs, c())
			}
		}
		for _, msg := range msgs {
			if _, quit := msg.(tea.QuitMsg); quit {
				return next.(Model), true
			}
		}
		return next.(Model), false
	}
	ctrlC := tea.KeyPressMsg{Code: 'c', Mod: tea.ModCtrl}
	m := replayModel(t)
	m.run.ID = "r1"
	m.client, m.st.Run.Status = &fleur.Client{}, "running"
	if _, quit := quits(m, ctrlC); !quit {
		t.Error("watching a run started elsewhere: ctrl+c just leaves")
	}
	asked, quit := quits(m.Started(), ctrlC)
	if quit || asked.confirm != "leave" || !strings.Contains(asked.status, "leave it running") {
		t.Errorf("quit %v, confirm %q, status %q", quit, asked.confirm, asked.status)
	}
	if _, quit := quits(asked, tea.KeyPressMsg{Code: 'q', Text: "q"}); !quit {
		t.Error("q leaves it running")
	}
	if stay, quit := quits(asked, tea.KeyPressMsg{Code: 'x', Text: "x"}); quit || stay.confirm != "" || stay.status != "" {
		t.Error("any other key stays")
	}
	m.st.Run.Status = "succeeded"
	if _, quit := quits(m.Started(), ctrlC); !quit {
		t.Error("nothing to ask once the run has ended")
	}
}
