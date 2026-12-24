package state

import (
	"fmt"
	"strings"
	"testing"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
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

func TestStepGroups(t *testing.T) {
	ev := func(seq int64, name string, d map[string]any) fleur.Event {
		return fleur.Event{Seq: seq, T: seq, Event: name, Data: d}
	}
	evs := []fleur.Event{
		ev(0, "workflow-start", map[string]any{"path": "", "n-steps": float64(2)}),
		ev(1, "step-start", map[string]any{"step": "prep", "path": "prep"}),
		ev(2, "step-done", map[string]any{"path": "prep"}),
		ev(3, "step-start", map[string]any{"step": "per", "path": "per"}),
		ev(4, "scatter-start", map[string]any{"path": "per", "n": float64(4)}),
	}
	seq := int64(5)
	for i := 0; i < 3; i++ { // three of four sub-workflow runs have started "qc"
		p := fmt.Sprintf("per/%d/qc", i)
		evs = append(evs,
			ev(seq, "workflow-start", map[string]any{"path": fmt.Sprintf("per/%d", i), "n-steps": float64(1)}),
			ev(seq, "step-start", map[string]any{"step": "qc", "path": p}),
			ev(seq+1, "task-start", map[string]any{"step": p, "workdir": "/w/" + p}))
		seq += 2
	}
	evs = append(evs,
		ev(seq, "task-running", map[string]any{"workdir": "/w/per/0/qc"}),
		ev(seq+1, "task-done", map[string]any{"workdir": "/w/per/1/qc", "exit": float64(0)}),
		ev(seq+2, "step-done", map[string]any{"path": "per/1/qc"}))
	gs := Fold(evs).StepGroups()
	if len(gs) != 3 {
		t.Fatalf("want prep, per, per/qc; got %d groups", len(gs))
	}
	if gs[0].Grouped() || gs[1].Grouped() || !gs[2].Grouped() {
		t.Errorf("only per/qc stands for several runs")
	}
	qc := gs[2]
	if qc.Key != "per/qc" || qc.Total != 4 || len(qc.Steps) != 3 {
		t.Errorf("per/qc: key %q total %d runs %d", qc.Key, qc.Total, len(qc.Steps))
	}
	if qc.ByStatus["running"] != 1 || qc.ByStatus["waiting"] != 1 || qc.ByStatus["done"] != 1 {
		t.Errorf("per/qc by status = %v", qc.ByStatus)
	}
	if qc.Status() != "running" || qc.End != 0 {
		t.Errorf("per/qc: status %s end %d", qc.Status(), qc.End)
	}
	// header: prep, per and per/qc, each counted once; only prep is done
	if done, total := Fold(evs).StepProgress(); done != 1 || total != 3 {
		t.Errorf("step progress = %d/%d, want 1/3", done, total)
	}
}

func TestTaskGroups(t *testing.T) {
	ev := func(seq int64, name string, d map[string]any) fleur.Event {
		return fleur.Event{Seq: seq, T: seq, Event: name, Data: d}
	}
	s := Fold([]fleur.Event{
		ev(1, "task-start", map[string]any{"step": "ref", "workdir": "/w/ref"}),
		ev(2, "task-start", map[string]any{"step": "per/0/call/0", "workdir": "/w/a"}),
		ev(3, "task-start", map[string]any{"step": "per/0/call/1", "workdir": "/w/b"}),
		ev(4, "task-start", map[string]any{"step": "per/1/call/0", "workdir": "/w/c"}),
		ev(5, "task-start", map[string]any{"step": "per/1/call/1", "workdir": "/w/d"}),
		ev(6, "task-running", map[string]any{"workdir": "/w/d"}),
		ev(7, "task-done", map[string]any{"workdir": "/w/a", "exit": float64(0)}),
		ev(8, "task-done", map[string]any{"workdir": "/w/b", "exit": float64(0)}),
		ev(9, "task-done", map[string]any{"workdir": "/w/c", "exit": float64(3)}),
	})
	gs := s.TaskGroups()
	if len(gs) != 2 || gs[0].Key != "ref" || gs[1].Key != "per/call" {
		t.Fatalf("groups = %v", gs)
	}
	if gs[0].Fold() || !gs[1].Fold() {
		t.Error("only per/call folds")
	}
	var order []string
	for _, tk := range gs[1].Tasks {
		order = append(order, tk.Workdir)
	}
	// failed, running, then finished newest first
	if got := strings.Join(order, " "); got != "/w/c /w/d /w/b /w/a" {
		t.Errorf("order = %s", got)
	}
	if gs[1].Status() != "failed" || gs[1].Count["succeeded"] != 2 {
		t.Errorf("status %s counts %v", gs[1].Status(), gs[1].Count)
	}
}

func TestSampleGroups(t *testing.T) {
	ev := func(seq int64, name string, d map[string]any) fleur.Event {
		return fleur.Event{Seq: seq, T: seq, Event: name, Data: d}
	}
	task := func(seq int64, label, tag string) fleur.Event {
		return ev(seq, "task-start", map[string]any{"step": label, "tag": tag, "workdir": "/w/" + label})
	}
	step := func(seq int64, path string) fleur.Event {
		return ev(seq, "step-start", map[string]any{"step": path, "path": path})
	}
	s := Fold([]fleur.Event{
		task(1, "ref", ""),
		step(2, "per/1/qc"), task(3, "per/1/qc", "s2"), // sample 2 starts first
		step(4, "per/0/qc"), task(5, "per/0/qc", "s1"),
		ev(6, "task-done", map[string]any{"workdir": "/w/per/0/qc", "exit": float64(0)}),
		ev(7, "step-done", map[string]any{"path": "per/0/qc"}),
		step(8, "per/0/trim"), ev(9, "step-skipped", map[string]any{"path": "per/0/trim"}),
		step(10, "per/0/call"),
		ev(11, "scatter-start", map[string]any{"path": "per/0/call", "n": float64(2)}),
		task(12, "per/0/call/0", "s1 chr1"), task(13, "per/0/call/1", "s1 chr2"),
		ev(14, "task-running", map[string]any{"workdir": "/w/per/0/call/0"}),
		ev(15, "task-done", map[string]any{"workdir": "/w/per/1/qc", "exit": float64(3)}),
	})
	gs := s.SampleGroups()
	if len(gs) != 3 || gs[0].Key != "ref" || gs[1].Key != "per/0" || gs[2].Key != "per/1" {
		t.Fatalf("groups = %v %v %v", gs[0].Key, gs[1].Key, gs[2].Key)
	}
	if gs[0].Fold() || gs[0].Chain != nil {
		t.Error("ref is a plain task")
	}
	s1 := gs[1]
	if s1.Name != "s1" || len(s1.Tasks) != 3 {
		t.Errorf("per/0: name %q, %d tasks", s1.Name, len(s1.Tasks))
	}
	var chain []string
	for _, c := range s1.Chain {
		chain = append(chain, fmt.Sprintf("%s:%s:%d/%d", c.Name, c.Status, c.Done, c.ScatterN))
	}
	if got := strings.Join(chain, " "); got != "qc:done:0/0 trim:skipped:0/0 call:running:0/2" {
		t.Errorf("per/0 chain = %s", got)
	}
	if c := gs[2].Chain; len(c) != 3 || c[0].Status != "failed" || c[1].Status != "pending" {
		t.Errorf("per/1 chain = %+v", c)
	}
}

func TestTaskFiles(t *testing.T) {
	evs, err := fleur.ReadEvents("testdata/read-qc.events.jsonl")
	if err != nil {
		t.Fatal(err)
	}
	s := Fold(evs)
	for _, wd := range s.TaskOrder {
		tk := s.Tasks[wd]
		if !strings.HasPrefix(tk.Label, "stats/") {
			continue
		}
		if len(tk.Inputs) == 0 || tk.Inputs[0].Param != "sample" || tk.Inputs[0].Size == 0 {
			t.Errorf("%s inputs: %+v", tk.Label, tk.Inputs)
		}
		if len(tk.Outputs) == 0 || tk.Outputs[0].Param != "stats" {
			t.Errorf("%s outputs: %+v", tk.Label, tk.Outputs)
		}
		if tk.Resources == nil || tk.Resources.Cores != 1 || tk.Resources.RAM != 256 {
			t.Errorf("%s resources: %+v", tk.Label, tk.Resources)
		}
	}
}

func TestUpcomingSteps(t *testing.T) {
	ev := func(seq int64, name string, d map[string]any) fleur.Event {
		return fleur.Event{Seq: seq, T: seq, Event: name, Data: d}
	}
	s := Fold([]fleur.Event{
		ev(1, "run-start", map[string]any{"name": "r"}),
		ev(2, "workflow-start", map[string]any{"path": "", "n-steps": float64(3),
			"steps": []any{"ref", "per", "report"}}),
		ev(3, "step-start", map[string]any{"path": "ref", "step": "ref"}),
		ev(4, "step-start", map[string]any{"path": "per", "step": "per"}),
		ev(5, "workflow-start", map[string]any{"path": "per/0", "n-steps": float64(2),
			"steps": []any{"qc", "align"}}),
		ev(6, "workflow-start", map[string]any{"path": "per/1", "n-steps": float64(2),
			"steps": []any{"qc", "align"}}),
		ev(7, "step-start", map[string]any{"path": "per/0/qc", "step": "qc"}),
	})
	var got []string
	for _, g := range s.StepGroups() {
		got = append(got, g.Key+":"+g.Status())
	}
	want := "ref:waiting per:waiting per/qc:waiting per/align:pending report:pending"
	if strings.Join(got, " ") != want {
		t.Errorf("groups %v, want %s", got, want)
	}
	if done, total := s.StepProgress(); done != 0 || total != 5 {
		t.Errorf("progress %d/%d, want 0/5", done, total)
	}
}

func TestCachedTaskLinks(t *testing.T) {
	f := func(p string) []any { return []any{map[string]any{"param": "x", "class": "File", "path": p}} }
	var evs []fleur.Event
	add := func(name string, d map[string]any) {
		evs = append(evs, fleur.Event{Seq: int64(len(evs) + 1), T: 1, Event: name, Data: d})
	}
	add("task-cached", map[string]any{"workdir": "/w/a", "step": "a"})
	add("task-outputs", map[string]any{"workdir": "/w/a", "outputs": f("/w/a/out/x")})
	add("task-cached", map[string]any{"workdir": "/w/b", "step": "b", "inputs": f("/w/a/out/x")})
	s := Fold(evs)
	if len(s.Tasks["/w/b"].Inputs) != 1 || s.producers["/w/a/out/x"] != "/w/a" {
		t.Errorf("cached task's inputs not linked: %+v", s.Tasks["/w/b"])
	}
	if c := s.consumers["/w/a/out/x"]; len(c) != 1 || c[0] != "/w/b" {
		t.Errorf("consumers = %v", c)
	}
}
