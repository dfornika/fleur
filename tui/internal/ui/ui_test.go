package ui

import (
	"regexp"
	"strings"
	"testing"

	tea "charm.land/bubbletea/v2"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
)

var ansi = regexp.MustCompile(`\x1b\[[0-9;?]*[ -/]*[@-~]`)

func plain(m Model) string { return ansi.ReplaceAllString(m.View().Content, "") }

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
		"stats 4/4", "report", "stats/0", "q quit"} {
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
