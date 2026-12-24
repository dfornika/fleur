package state

import (
	"fmt"
	"testing"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
)

// etaEvents: a scatter of 10 over one tool; tasks 0-2 cached or done in
// 10 s, 3 and 4 running since t=10 s, the rest waiting; then a gather.
func etaEvents() []fleur.Event {
	var evs []fleur.Event
	add := func(t int64, ev string, d map[string]any) {
		evs = append(evs, fleur.Event{Seq: int64(len(evs) + 1), T: t, Event: ev, Data: d})
	}
	add(1, "run-start", map[string]any{"name": "r"})
	add(1, "workflow-start", map[string]any{"path": "", "n-steps": 2.0, "steps": []any{"align", "gather"}})
	add(1, "step-start", map[string]any{"path": "align", "step": "align"})
	add(1, "scatter-start", map[string]any{"path": "align", "n": 10.0})
	add(1, "task-cached", map[string]any{"workdir": "/0", "step": "align/0"})
	for i := 1; i < 5; i++ {
		wd := fmt.Sprintf("/%d", i)
		add(1, "task-start", map[string]any{"workdir": wd, "step": fmt.Sprintf("align/%d", i)})
		if i < 3 {
			add(1000, "task-running", map[string]any{"workdir": wd})
			add(11000, "task-done", map[string]any{"workdir": wd, "success?": true, "exit": 0.0})
		} else {
			add(11000, "task-running", map[string]any{"workdir": wd})
		}
	}
	return evs
}

func TestEta(t *testing.T) {
	s := Fold(etaEvents())
	// 5 waiting x 10 s + 2 running with 6 s left each, two at a time; the
	// cached task and the time in the queue do not count
	want := int64((5*10000 + 2*6000) / 2)
	if got := s.Etas(15000)["align"]; got != want {
		t.Errorf("align needs %d ms, want %d", got, want)
	}
	ms, least, ok := s.Eta(15000)
	if !ok || ms != want || !least {
		t.Errorf("run: %d, least %v, ok %v; want %d and at least (gather is unknown)", ms, least, ok, want)
	}
	s.Apply(fleur.Event{Seq: 98, T: 15500, Event: "step-start", Data: map[string]any{"path": "gather", "step": "gather"}})
	if _, _, ok := s.Eta(15500); ok {
		t.Error("no estimate for the run while a step in progress has none")
	}
	s.Apply(fleur.Event{Seq: 99, T: 16000, Event: "run-summary", Data: map[string]any{"status": "failed"}})
	if _, _, ok := s.Eta(17000); ok {
		t.Error("an ended run has no time left")
	}
}

func TestEtaText(t *testing.T) {
	for ms, want := range map[int64]string{0: "5s", 31000: "35s", 61000: "2m", 3600000: "1h00m", 4000000: "1h10m"} {
		if got := EtaText(ms); got != want {
			t.Errorf("EtaText(%d) = %s, want %s", ms, got, want)
		}
	}
}
