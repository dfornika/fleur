package state

import (
	"testing"

	"github.com/dfornika/fleur/tui/internal/fleur"
)

// testdata/read-qc.events.jsonl is a real recorded run of
// workflows/read-qc (4 scattered stats tasks, then a report).
func TestFoldReadQC(t *testing.T) {
	evs, err := fleur.ReadEvents("testdata/read-qc.events.jsonl")
	if err != nil {
		t.Fatal(err)
	}
	s := Fold(evs)
	if s.Run.Status != "succeeded" || s.Run.Name == "" {
		t.Errorf("run = %+v", s.Run)
	}
	if s.Executed != 5 || s.Cached != 0 || s.Failed != 0 {
		t.Errorf("counts: executed %d cached %d failed %d", s.Executed, s.Cached, s.Failed)
	}
	if got := s.StepOrder; len(got) != 2 || got[0] != "stats" || got[1] != "report" {
		t.Errorf("step order = %v", got)
	}
	if st := s.Steps["stats"]; st.ScatterN != 4 || st.ScatterDone != 4 || st.Status != "done" {
		t.Errorf("stats step = %+v", st)
	}
	for _, wd := range s.TaskOrder {
		task := s.Tasks[wd]
		if task.Status != "succeeded" || task.Exit == nil || *task.Exit != 0 {
			t.Errorf("task %s = %+v", task.Label, task)
		}
		if task.Usage == nil || task.Usage.MaxRSSKiB <= 0 {
			t.Errorf("task %s has no usage", task.Label)
		}
	}
	if s.Seq != int64(len(evs)) {
		t.Errorf("seq %d, %d events", s.Seq, len(evs))
	}
}

func TestFailedRunCancelsWhatWasRunning(t *testing.T) {
	ev := func(seq int64, name string, d map[string]any) fleur.Event {
		return fleur.Event{Seq: seq, T: seq, Event: name, Data: d}
	}
	s := Fold([]fleur.Event{
		ev(1, "run-start", map[string]any{"name": "r"}),
		ev(2, "step-start", map[string]any{"step": "a", "path": "a"}),
		ev(3, "task-start", map[string]any{"step": "a", "workdir": "/w/a"}),
		ev(4, "task-start", map[string]any{"step": "b", "workdir": "/w/b"}),
		ev(5, "task-done", map[string]any{"workdir": "/w/a", "exit": float64(2), "success?": false}),
		ev(6, "tool-failed", map[string]any{"workdir": "/w/a", "exit": float64(2)}),
		ev(7, "run-summary", map[string]any{"status": "failed", "error": "boom"}),
	})
	if s.Tasks["/w/a"].Status != "failed" || *s.Tasks["/w/a"].Exit != 2 {
		t.Errorf("a = %+v", s.Tasks["/w/a"])
	}
	if s.Tasks["/w/b"].Status != "cancelled" || s.Steps["a"].Status != "cancelled" {
		t.Errorf("b = %+v, step a = %+v", s.Tasks["/w/b"], s.Steps["a"])
	}
	if s.Run.Error != "boom" || s.Failed != 1 {
		t.Errorf("run = %+v failed %d", s.Run, s.Failed)
	}
}

func TestTaskTags(t *testing.T) {
	ev := func(seq int64, name string, d map[string]any) fleur.Event {
		return fleur.Event{Seq: seq, T: seq, Event: name, Data: d}
	}
	s := Fold([]fleur.Event{
		ev(1, "task-start", map[string]any{"step": "stats/2", "tag": "sampleC", "workdir": "/w/c"}),
		ev(2, "task-cached", map[string]any{"step": "stats/0", "tag": "sampleA", "workdir": "/w/a"}),
		ev(3, "task-start", map[string]any{"step": "report", "workdir": "/w/r"}),
	})
	for wd, want := range map[string]string{"/w/c": "stats/2 (sampleC)", "/w/a": "stats/0 (sampleA)", "/w/r": "report"} {
		if got := s.Tasks[wd].Name(); got != want {
			t.Errorf("%s: Name() = %q, want %q", wd, got, want)
		}
	}
}
