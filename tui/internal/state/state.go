// Package state folds a run's events into the state the TUI renders: a
// small mirror of fleur.events/apply-event (run, counts, steps, tasks). Like
// the Clojure reducer it uses only event timestamps, so folding a finished
// run's events.jsonl gives the same picture the live view showed.
package state

import (
	"fmt"
	"strings"

	"github.com/dfornika/fleur/tui/internal/fleur"
)

// Run is the run-level summary.
type Run struct {
	ID, Name, Status, Workdir, Executor, Error string
	Start, End                                 int64
}

// Step is a workflow step (keyed by its path, "align" or "sample/2/align").
type Step struct {
	Path, Name, Status string
	Start, End         int64
	ScatterN           int
	ScatterDone        int
}

// Usage is a finished task's measured resource usage.
type Usage struct {
	WallSecs, UserSecs, SysSecs float64
	MaxRSSKiB                   int64
}

// Task is one tool invocation (keyed by its work directory).
type Task struct {
	Workdir, Label, Status, JobID, Reason string
	Tag                                   string // fleur:tag, e.g. a sample id
	Attempt                               int
	Exit                                  *int
	Start, End                            int64
	Usage                                 *Usage
}

// State is a run's state after `Seq` events.
type State struct {
	Seq                               int64
	Updated                           int64
	Run                               Run
	Steps                             map[string]*Step
	StepOrder                         []string
	Tasks                             map[string]*Task
	TaskOrder                         []string
	Executed, Cached, Failed, Retries int
	StepsTotal, StepsDone             int
}

// New is the empty state.
func New() *State {
	return &State{Steps: map[string]*Step{}, Tasks: map[string]*Task{}}
}

func str(d map[string]any, k string) string {
	switch v := d[k].(type) {
	case string:
		return v
	case nil:
		return ""
	default:
		return fmt.Sprint(v)
	}
}

func num(d map[string]any, k string) (float64, bool) {
	v, ok := d[k].(float64) // encoding/json decodes numbers as float64
	return v, ok
}

// pathKey joins a task/step path (a JSON array or a string) with "/".
func pathKey(v any) string {
	switch p := v.(type) {
	case string:
		return p
	case []any:
		parts := make([]string, len(p))
		for i, x := range p {
			if f, ok := x.(float64); ok {
				parts[i] = fmt.Sprint(int64(f))
			} else {
				parts[i] = fmt.Sprint(x)
			}
		}
		return strings.Join(parts, "/")
	}
	return ""
}

// Name is the task's display name: its label, then its tag in parentheses
// when it has one ("align/2 (sampleC)"), as in Fleur's CLI log lines.
func (t *Task) Name() string {
	if t.Tag == "" {
		return t.Label
	}
	return t.Label + " (" + t.Tag + ")"
}

func (s *State) task(wd string) *Task {
	t, ok := s.Tasks[wd]
	if !ok {
		t = &Task{Workdir: wd}
		s.Tasks[wd] = t
		s.TaskOrder = append(s.TaskOrder, wd)
	}
	return t
}

// Apply folds one event into the state. Unknown events only advance Seq.
func (s *State) Apply(ev fleur.Event) {
	d := ev.Data
	s.Seq, s.Updated = ev.Seq, ev.T
	switch ev.Event {
	case "run-start":
		s.Run = Run{ID: str(d, "run-id"), Name: str(d, "name"), Status: "running",
			Workdir: str(d, "workdir"), Executor: str(d, "executor"), Start: ev.T}
	case "run-summary":
		s.Run.Status, s.Run.End, s.Run.Error = str(d, "status"), ev.T, str(d, "error")
		if s.Run.Status == "failed" || s.Run.Status == "cancelled" {
			for _, st := range s.Steps {
				if st.Status == "running" {
					st.Status = "cancelled"
				}
			}
			for _, t := range s.Tasks {
				switch t.Status {
				case "submitted", "queued", "running":
					t.Status = "cancelled"
				}
			}
		}
	case "workflow-start":
		if n, ok := num(d, "n-steps"); ok {
			s.StepsTotal += int(n)
		}
	case "step-start":
		k := pathKey(d["path"])
		if _, ok := s.Steps[k]; !ok {
			s.StepOrder = append(s.StepOrder, k)
		}
		s.Steps[k] = &Step{Path: k, Name: str(d, "step"), Status: "running", Start: ev.T}
	case "step-done", "step-skipped":
		if st := s.Steps[pathKey(d["path"])]; st != nil {
			st.Status, st.End = "done", ev.T
			if ev.Event == "step-skipped" {
				st.Status = "skipped"
			}
		}
		s.StepsDone++
	case "scatter-start", "scatter-progress", "scatter-done":
		if st := s.Steps[pathKey(d["path"])]; st != nil {
			if n, ok := num(d, "n"); ok {
				st.ScatterN = int(n)
			}
			if done, ok := num(d, "done"); ok {
				st.ScatterDone = int(done)
			}
			if ev.Event == "scatter-done" {
				st.ScatterDone = st.ScatterN
			}
		}
	case "task-start":
		t := s.task(str(d, "workdir"))
		t.Label, t.Status, t.Start = str(d, "step"), "submitted", ev.T
		if tag := str(d, "tag"); tag != "" {
			t.Tag = tag
		}
		if a, ok := num(d, "attempt"); ok {
			t.Attempt = int(a)
		}
	case "task-submitted":
		t := s.task(str(d, "workdir"))
		t.JobID, t.Status = str(d, "job-id"), "queued"
	case "task-state":
		t := s.task(str(d, "workdir"))
		switch str(d, "state") {
		case "running":
			t.Status = "running"
		case "pending":
			t.Status = "queued"
		}
	case "task-done":
		t := s.task(str(d, "workdir"))
		ok, has := d["success?"].(bool)
		if !has {
			e, _ := num(d, "exit")
			ok = e == 0
		}
		t.Status, t.End = "failed", ev.T
		if ok {
			t.Status = "succeeded"
		}
		if e, has := num(d, "exit"); has {
			x := int(e)
			t.Exit = &x
		}
		t.Reason = str(d, "reason")
		if u, has := d["usage"].(map[string]any); has {
			t.Usage = &Usage{}
			t.Usage.WallSecs, _ = num(u, "wall-secs")
			t.Usage.UserSecs, _ = num(u, "user-secs")
			t.Usage.SysSecs, _ = num(u, "sys-secs")
			rss, _ := num(u, "max-rss-kib")
			t.Usage.MaxRSSKiB = int64(rss)
		}
		s.Executed++
	case "task-cached":
		t := s.task(str(d, "workdir"))
		t.Label, t.Status, t.Start, t.End = str(d, "step"), "cached", ev.T, ev.T
		if tag := str(d, "tag"); tag != "" {
			t.Tag = tag
		}
		s.Cached++
	case "task-retry":
		s.task(str(d, "workdir")).Status = "retried"
		s.Retries++
	case "tool-failed":
		t := s.task(str(d, "workdir"))
		t.Status = "failed"
		s.Failed++
	}
}

// Fold applies events to a new state.
func Fold(evs []fleur.Event) *State {
	s := New()
	for _, ev := range evs {
		s.Apply(ev)
	}
	return s
}
