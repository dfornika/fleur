package ui

import (
	"regexp"
	"strings"
	"testing"

	tea "charm.land/bubbletea/v2"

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
		"stats 4/4", "report", "▸ stats (4)", "✓ 4", "peak mem", "showing all", "q quit"} {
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
	if out := plain(m); !strings.Contains(out, "showing active") || !strings.Contains(out, "no active tasks") {
		t.Errorf("active filter:\n%s", out)
	}
	m = press(m, "f", "f") // done: groups unfold while filtering
	if out := plain(m); !strings.Contains(out, "showing done") || !strings.Contains(out, "stats/0") {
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
	if !strings.Contains(out, "/"+tag+"█") || !strings.Contains(out, "stats/2") || strings.Contains(out, "stats/1 ") {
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
	if out := plain(m); !strings.Contains(out, "by sample") || !strings.Contains(out, "stats/0") ||
		strings.Index(out, "stats/0") > strings.Index(out, "stats/3") {
		t.Errorf("by sample:\n%s", out)
	}
}
