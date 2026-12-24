// Package state folds a run's events into the state the TUI renders: a
// small mirror of fleur.events/apply-event (run, counts, steps, tasks). Like
// the Clojure reducer it uses only event timestamps, so folding a finished
// run's events.jsonl gives the same picture the live view showed.
package state

import (
	"fmt"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
)

// Run is the run-level summary.
type Run struct {
	ID, Name, Status, Workdir, Executor, Error string
	Cwd                                        string // where it was started
	Rerunnable                                 bool   // `cwl-runner --rerun` can repeat it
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

// File is one of a task's input or output files (fleur.task/file-manifest).
type File struct {
	Param, Class, Path, Checksum string
	Size                         int64
}

// Resources are what a task asked for (cores, RAM in MiB, time limit in s).
type Resources struct {
	Cores     float64
	RAM       int64
	TimeLimit int64
}

// Task is one tool invocation (keyed by its work directory).
type Task struct {
	Workdir, Label, Status, JobID, Reason string
	Tag                                   string // fleur:tag, e.g. a sample id
	Attempt                               int
	Exit                                  *int
	Start, End                            int64
	Running                               int64 // when it left the queue, if known
	Usage                                 *Usage
	Resources                             *Resources
	Inputs, Outputs                       []File
	TimedOut                              bool
	MaxAttempts                           int // known once the task was retried
}

// files reads a task event's file manifest.
func files(v any) []File {
	vs, _ := v.([]any)
	var out []File
	for _, x := range vs {
		d, ok := x.(map[string]any)
		if !ok {
			continue
		}
		size, _ := num(d, "size")
		out = append(out, File{Param: str(d, "param"), Class: str(d, "class"), Path: str(d, "path"),
			Checksum: str(d, "checksum"), Size: int64(size)})
	}
	return out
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
	StepsTotal, StepsDone             int                 // every step run (scatter jobs count separately)
	workflowSteps                     map[string]int      // steps per (sub-)workflow, by path without scatter indices
	workflowOrder                     []string            // those paths, in order of first start
	workflowNames                     map[string][]string // their steps' names, in run order (workflow-start :steps)
	producers                         map[string]string   // output file path -> the task (work dir) that made it
	consumers                         map[string][]string // input file path -> the tasks that read it
}

// New is the empty state.
func New() *State {
	return &State{Steps: map[string]*Step{}, Tasks: map[string]*Task{}, workflowSteps: map[string]int{},
		workflowNames: map[string][]string{},
		producers:     map[string]string{}, consumers: map[string][]string{}}
}

// Producer is the task whose output is the file at `path` (or, for a file
// inside an output directory, that directory's task), or nil: a workflow
// input, or made before this run (a resumed run's cached tasks report their
// outputs too).
func (s *State) Producer(path string) *Task {
	for p := path; p != "" && p != "/" && p != "."; p = filepath.Dir(p) {
		if wd, ok := s.producers[p]; ok {
			return s.Tasks[wd]
		}
	}
	return nil
}

// Consumers are the tasks that took the file at `path` as an input.
func (s *State) Consumers(path string) []*Task {
	var out []*Task
	for _, wd := range s.consumers[path] {
		out = append(out, s.Tasks[wd])
	}
	return out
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
			Workdir: str(d, "workdir"), Executor: str(d, "executor"), Start: ev.T,
			Cwd: str(d, "cwd")}
		s.Run.Rerunnable, _ = d["rerunnable"].(bool)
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
			key, _ := stepKey(pathKey(d["path"]))
			s.workflowSteps[key] = int(n)
		}
		if names, ok := d["steps"].([]any); ok {
			key, _ := stepKey(pathKey(d["path"]))
			if _, seen := s.workflowNames[key]; !seen {
				s.workflowOrder = append(s.workflowOrder, key)
				for _, x := range names {
					if n, ok := x.(string); ok {
						s.workflowNames[key] = append(s.workflowNames[key], n)
					}
				}
			}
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
		if r, ok := d["resources"].(map[string]any); ok {
			t.Resources = &Resources{}
			t.Resources.Cores, _ = num(r, "cores")
			ram, _ := num(r, "ram")
			tl, _ := num(r, "time-limit")
			t.Resources.RAM, t.Resources.TimeLimit = int64(ram), int64(tl)
		}
		s.setInputs(t, d)
	case "task-outputs":
		t := s.task(str(d, "workdir"))
		t.Outputs = files(d["outputs"])
		for _, f := range t.Outputs {
			s.producers[f.Path] = t.Workdir
		}
	case "task-submitted":
		t := s.task(str(d, "workdir"))
		t.JobID, t.Status = str(d, "job-id"), "queued"
	case "task-running": // the local executor admitted it
		t := s.task(str(d, "workdir"))
		t.Status, t.Running = "running", ev.T
		if s.Run.Status == "failed" || s.Run.Status == "cancelled" {
			t.Status = "cancelled" // admitted just as the run failed
		}
	case "task-state":
		t := s.task(str(d, "workdir"))
		switch str(d, "state") {
		case "running":
			t.Status = "running"
			if t.Running == 0 {
				t.Running = ev.T
			}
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
		if ok { // executed = ran and succeeded, as the engine and the CLI count
			s.Executed++
		}
	case "task-cached":
		t := s.task(str(d, "workdir"))
		t.Label, t.Status, t.Start, t.End = str(d, "step"), "cached", ev.T, ev.T
		if tag := str(d, "tag"); tag != "" {
			t.Tag = tag
		}
		s.setInputs(t, d)
		s.Cached++
	case "task-retry":
		t := s.task(str(d, "workdir"))
		t.Status = "retried"
		if r := str(d, "reason"); r != "" {
			t.Reason = r
		}
		if n, ok := num(d, "max-attempts"); ok {
			t.MaxAttempts = int(n)
		}
		if e, ok := num(d, "exit"); ok && t.Exit == nil {
			x := int(e)
			t.Exit = &x
		}
		s.Retries++
	case "tool-failed":
		t := s.task(str(d, "workdir"))
		t.Status = "failed"
		if r := str(d, "reason"); r != "" {
			t.Reason = r
		}
		if to, _ := d["timed-out?"].(bool); to {
			t.TimedOut = true
		}
		s.Failed++
	}
}

// setInputs records the files task t reads, from its task-start or
// task-cached event.
func (s *State) setInputs(t *Task, d map[string]any) {
	t.Inputs = files(d["inputs"])
	for _, f := range t.Inputs {
		s.consumers[f.Path] = append(s.consumers[f.Path], t.Workdir)
	}
}

// StepProgress counts steps the way the steps pane shows them: a step inside
// a scattered sub-workflow counts once (not once per scatter job). total is
// the number of steps of every (sub-)workflow started so far; done counts the
// steps whose runs have all ended (done or skipped).
func (s *State) StepProgress() (done, total int) {
	for _, n := range s.workflowSteps {
		total += n
	}
	for _, g := range s.StepGroups() {
		if st := g.Status(); st == "done" || st == "skipped" {
			done++
		}
	}
	return done, total
}

// Fold applies events to a new state.
func Fold(evs []fleur.Event) *State {
	s := New()
	for _, ev := range evs {
		s.Apply(ev)
	}
	return s
}

// StepGroup is one workflow step with all its runs: a top-level step is a
// group of one; a step inside a scattered sub-workflow ("per_sample/7/qc")
// runs once per scatter job and is grouped under its path without scatter
// indices ("per_sample/qc").
type StepGroup struct {
	Key      string         // the step path without scatter indices
	Steps    []*Step        // its runs, in start order
	ByStatus map[string]int // runs per status; a started run whose tasks all
	// wait for the executor (queued, or for free cores) counts as "waiting"
	Total      int   // expected runs (the enclosing scatter's size), 0 if unknown
	Start, End int64 // first start; last end once every expected run has ended
}

// Status summarizes the group: pending if it has not started; failed or
// cancelled if any run is; running while any run is or more are expected;
// otherwise its runs' common status.
func (g *StepGroup) Status() string {
	if len(g.Steps) == 0 {
		return "pending"
	}
	for _, st := range []string{"failed", "cancelled", "running", "waiting"} {
		if g.ByStatus[st] > 0 {
			return st
		}
	}
	if g.Total > len(g.Steps) {
		return "running"
	}
	if len(g.Steps) > 0 && g.ByStatus["skipped"] == len(g.Steps) {
		return "skipped"
	}
	return "done"
}

// Grouped reports whether the group stands for scattered runs (rather than
// one step).
func (g *StepGroup) Grouped() bool {
	if len(g.Steps) == 0 {
		return false
	}
	return len(g.Steps) > 1 || g.Total > 1 || (len(g.Steps) == 1 && g.Key != g.Steps[0].Path)
}

// StepKey is a task label or step path without its scatter indices
// ("per_sample/3/call/1" → "per_sample/call"): the key of its group.
func StepKey(path string) string {
	k, _ := stepKey(path)
	return k
}

// stepKey drops scatter indices (all-digit segments) from a step path, and
// returns the path of the innermost scattered step ("" if none).
func stepKey(path string) (key, scatterParent string) {
	segs := strings.Split(path, "/")
	kept := make([]string, 0, len(segs))
	for i, s := range segs {
		if s != "" && strings.Trim(s, "0123456789") == "" {
			scatterParent = strings.Join(segs[:i], "/")
			continue
		}
		kept = append(kept, s)
	}
	return strings.Join(kept, "/"), scatterParent
}

// StepGroups groups the steps by their path without scatter indices, in
// order of first start.
func (s *State) StepGroups() []*StepGroup {
	var out []*StepGroup
	byKey := map[string]*StepGroup{}
	// labels of the tasks executing right now (label = step path + index)
	var active []string
	for _, t := range s.Tasks {
		if t.Status == "running" {
			active = append(active, t.Label)
		}
	}
	executing := func(path string) bool {
		for _, l := range active {
			if l == path || strings.HasPrefix(l, path+"/") {
				return true
			}
		}
		return false
	}
	for _, k := range s.StepOrder {
		st := s.Steps[k]
		if st == nil {
			continue
		}
		key, parent := stepKey(st.Path)
		g := byKey[key]
		if g == nil {
			g = &StepGroup{Key: key, ByStatus: map[string]int{}, Start: st.Start}
			if p := s.Steps[parent]; p != nil && parent != "" {
				g.Total = p.ScatterN
			}
			byKey[key] = g
			out = append(out, g)
		}
		g.Steps = append(g.Steps, st)
		status := st.Status
		if status == "running" && !executing(st.Path) {
			status = "waiting"
		}
		g.ByStatus[status]++
		if st.Start < g.Start {
			g.Start = st.Start
		}
	}
	for _, g := range out {
		ended := 0
		var last int64
		for _, st := range g.Steps {
			if st.End > 0 {
				ended++
				last = max(last, st.End)
			}
		}
		if ended == len(g.Steps) && ended >= g.Total {
			g.End = last
		}
	}
	// then the steps not started yet, of every (sub-)workflow started so
	// far (workflow-start lists its steps), in pipeline order: a
	// sub-workflow's steps right after the step that runs it
	seen := map[string]bool{}
	var walk func(wk string)
	walk = func(wk string) {
		if seen[wk] {
			return
		}
		seen[wk] = true
		for _, name := range s.workflowNames[wk] {
			key := name
			if wk != "" {
				key = wk + "/" + name
			}
			if byKey[key] == nil {
				g := &StepGroup{Key: key, ByStatus: map[string]int{}}
				byKey[key] = g
				out = append(out, g)
			}
			walk(key)
		}
	}
	for _, wk := range s.workflowOrder {
		walk(wk)
	}
	return out
}

// TaskGroup is the tasks of one step (keyed like StepGroup: the label
// without scatter indices), for the folding task list.
type TaskGroup struct {
	Key   string
	Name  string         // display name: Key, or a sample group's tag
	Tasks []*Task        // by step: failed, active, then finished (newest first); by sample: by start
	Count map[string]int // tasks per status
	Chain []StepCell     // by sample: the job's steps in pipeline order
}

// StepCell is one step of a sample's pipeline: its status ("pending" if
// it has not started) and, for a scattered step, its jobs done/total.
type StepCell struct {
	Name           string
	Status         string
	Done, ScatterN int
}

// Fold reports whether the group stands for several (scattered) tasks and
// so gets a foldable header row; a plain one-task step does not.
func (g *TaskGroup) Fold() bool {
	return len(g.Tasks) > 1 || (len(g.Tasks) == 1 && g.Tasks[0].Label != g.Key)
}

// Status summarizes the group: failed if a task failed, running while any
// task is active, otherwise done (or cached if every task was).
func (g *TaskGroup) Status() string {
	switch {
	case g.Count["failed"] > 0:
		return "failed"
	case g.Count["running"] > 0:
		return "running"
	case g.Count["queued"] > 0:
		return "queued"
	case g.Count["submitted"] > 0:
		return "submitted"
	case g.Count["cancelled"] > 0:
		return "cancelled"
	case g.Count["cached"] == len(g.Tasks):
		return "cached"
	}
	return "succeeded"
}

// StatusRank orders tasks within a group: what needs attention first.
func StatusRank(st string) int {
	switch st {
	case "failed":
		return 0
	case "running":
		return 1
	case "submitted", "queued":
		return 2
	case "retried":
		return 3
	}
	return 4
}

// TaskGroups groups the tasks by step, in order of each step's first task.
func (s *State) TaskGroups() []*TaskGroup {
	var out []*TaskGroup
	byKey := map[string]*TaskGroup{}
	for _, wd := range s.TaskOrder {
		t := s.Tasks[wd]
		key, _ := stepKey(t.Label)
		g := byKey[key]
		if g == nil {
			g = &TaskGroup{Key: key, Name: key, Count: map[string]int{}}
			byKey[key] = g
			out = append(out, g)
		}
		g.Tasks = append(g.Tasks, t)
		g.Count[t.Status]++
	}
	for _, g := range out {
		sort.SliceStable(g.Tasks, func(i, j int) bool {
			a, b := g.Tasks[i], g.Tasks[j]
			ra, rb := StatusRank(a.Status), StatusRank(b.Status)
			if ra != rb {
				return ra < rb
			}
			if ra >= 3 { // finished: newest first
				return a.End > b.End
			}
			return a.Start < b.Start
		})
	}
	return out
}

// jobKey is the outermost scatter job a task belongs to: its label up to
// the first scatter index ("per_sample/3/call/1" → "per_sample/3"), or ""
// for a task outside any scatter.
func jobKey(label string) string {
	segs := strings.Split(label, "/")
	for i, seg := range segs {
		if seg != "" && strings.Trim(seg, "0123456789") == "" {
			return strings.Join(segs[:i+1], "/")
		}
	}
	return ""
}

// SampleGroups groups the tasks by sample: by the outermost scatter job
// they belong to (one per sample in a per-sample scatter), named by its
// tasks' shortest tag (the sample id; inner steps may add to it, as in
// "sample004 chr2"). A task outside any scatter is a group of its own.
// Tasks are in start order, and Chain is the job's steps, with the steps
// the other jobs have run and this one has not yet as "pending".
func (s *State) SampleGroups() []*TaskGroup {
	var out []*TaskGroup
	byKey := map[string]*TaskGroup{}
	for _, wd := range s.TaskOrder {
		t := s.Tasks[wd]
		key := jobKey(t.Label)
		if key == "" {
			key = t.Label
		}
		g := byKey[key]
		if g == nil {
			g = &TaskGroup{Key: key, Name: key, Count: map[string]int{}}
			byKey[key] = g
			out = append(out, g)
		}
		g.Tasks = append(g.Tasks, t)
		g.Count[t.Status]++
		if t.Tag != "" && (g.Name == key || len(t.Tag) < len(g.Name)) {
			g.Name = t.Tag
		}
	}
	// each job's steps by name relative to the job ("call"), in first-start
	// order across all jobs
	running, failed := map[string]bool{}, map[string]bool{}
	for _, t := range s.Tasks {
		switch t.Status {
		case "running":
			running[t.Label] = true
		case "failed":
			failed[t.Label] = true
		}
	}
	under := func(set map[string]bool, path string) bool {
		for l := range set {
			if l == path || strings.HasPrefix(l, path+"/") {
				return true
			}
		}
		return false
	}
	type cellAt struct {
		job, name string
	}
	cells := map[cellAt]*StepCell{}
	var names []string
	seen := map[string]bool{}
	for _, k := range s.StepOrder {
		st := s.Steps[k]
		if st == nil {
			continue
		}
		job := jobKey(st.Path)
		if job == "" || st.Path == job || byKey[job] == nil {
			continue
		}
		name := StepKey(strings.TrimPrefix(st.Path, job+"/"))
		if !seen[name] {
			seen[name] = true
			names = append(names, name)
		}
		status := st.Status
		switch {
		case under(failed, st.Path): // not "cancelled" when the run then stops
			status = "failed"
		case status == "running" && under(running, st.Path):
		case status == "running":
			status = "waiting"
		}
		c := cells[cellAt{job, name}]
		if c == nil {
			c = &StepCell{Name: name, Status: status}
			cells[cellAt{job, name}] = c
		} else if cellRank(status) < cellRank(c.Status) {
			c.Status = status
		}
		c.Done += st.ScatterDone
		c.ScatterN += st.ScatterN
	}
	out = byScatterIndex(out)
	for _, g := range out {
		sort.SliceStable(g.Tasks, func(i, j int) bool { return g.Tasks[i].Start < g.Tasks[j].Start })
		if g.Key == g.Tasks[0].Label && jobKey(g.Key) == "" {
			continue // a task outside any scatter
		}
		for _, n := range names {
			if c := cells[cellAt{g.Key, n}]; c != nil {
				g.Chain = append(g.Chain, *c)
			} else {
				g.Chain = append(g.Chain, StepCell{Name: n, Status: "pending"})
			}
		}
	}
	return out
}

// cellRank: when several runs make up one cell, the most telling status wins.
func cellRank(st string) int {
	switch st {
	case "failed":
		return 0
	case "running":
		return 1
	case "waiting":
		return 2
	case "cancelled":
		return 3
	case "done":
		return 4
	}
	return 5 // skipped
}

// byScatterIndex orders the jobs of one scatter by index (sample001,
// sample002, ... rather than in start order), each scatter's jobs where its
// first job started; other groups keep their place.
func byScatterIndex(gs []*TaskGroup) []*TaskGroup {
	index := func(key string) (parent string, i int) {
		cut := strings.LastIndex(key, "/")
		n, err := strconv.Atoi(key[cut+1:])
		if cut < 0 || err != nil {
			return "", -1
		}
		return key[:cut], n
	}
	blocks := map[string][]*TaskGroup{}
	var order []*TaskGroup // a group, or the first job of each scatter
	for _, g := range gs {
		p, i := index(g.Key)
		if i < 0 || g.Key == g.Tasks[0].Label && jobKey(g.Key) == "" {
			order = append(order, g)
			continue
		}
		if blocks[p] == nil {
			order = append(order, g)
		}
		blocks[p] = append(blocks[p], g)
	}
	var out []*TaskGroup
	for _, g := range order {
		p, i := index(g.Key)
		b := blocks[p]
		if i < 0 || b == nil {
			out = append(out, g)
			continue
		}
		sort.SliceStable(b, func(x, y int) bool {
			_, a := index(b[x].Key)
			_, c := index(b[y].Key)
			return a < c
		})
		out = append(out, b...)
		delete(blocks, p)
	}
	return out
}
