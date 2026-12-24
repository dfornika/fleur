package state

import (
	"fmt"
	"strings"
)

// LeafGroups are the step groups that do work themselves: not the steps
// that run a sub-workflow whose own steps are listed.
func (s *State) LeafGroups() []*StepGroup {
	gs := s.StepGroups()
	var out []*StepGroup
	for i, g := range gs {
		parent := false
		for j, o := range gs {
			if i != j && strings.HasPrefix(o.Key, g.Key+"/") {
				parent = true
				break
			}
		}
		if !parent {
			out = append(out, g)
		}
	}
	return out
}

// Progress is the group's runs by status and how many are expected (0
// before it starts): the scatter jobs of a scattered step, else its runs.
func (g *StepGroup) Progress() (map[string]int, int) {
	if len(g.Steps) == 0 {
		return nil, 0
	}
	if !g.Grouped() && g.Steps[0].ScatterN > 0 {
		st := g.Steps[0]
		c := map[string]int{"done": st.ScatterDone}
		if left := st.ScatterN - st.ScatterDone; left > 0 && (st.Status == "failed" || st.Status == "cancelled") {
			c[st.Status] = left
		}
		return c, st.ScatterN
	}
	return g.ByStatus, max(g.Total, len(g.Steps))
}

// Etas estimates, at `now` (epoch ms), how long each unfinished step still
// needs (ms, by group key): its tasks left at the mean duration of those
// that ran, spread over as many as are running now. A step is estimated
// once two of its tasks have run and while any is running. Cached tasks say
// nothing about speed and are not averaged.
func (s *State) Etas(now int64) map[string]int64 {
	out := map[string]int64{}
	if s.Run.Status != "running" {
		return out
	}
	tasks := map[string]*TaskGroup{}
	for _, g := range s.TaskGroups() {
		tasks[g.Key] = g
	}
	for _, g := range s.LeafGroups() {
		tg := tasks[g.Key]
		if tg == nil || g.End > 0 {
			continue
		}
		var sum, partial float64
		var n, ended, running int
		for _, t := range tg.Tasks {
			if t.Status == "succeeded" {
				if ms := t.ranFor(); ms > 0 {
					sum, n = sum+float64(ms), n+1
				}
			}
			switch t.Status {
			case "succeeded", "cached", "failed", "cancelled":
				ended++
			}
		}
		if n < 2 {
			continue
		}
		mean := sum / float64(n)
		for _, t := range tg.Tasks {
			if t.Status == "running" {
				running++
				partial += max(0, mean-float64(now-t.runStart()))
			}
		}
		if running == 0 {
			continue
		}
		// tasks expected: per run started so far (none for a skipped one),
		// over all the runs to come
		started := 0
		for _, st := range g.Steps {
			if st.Status != "skipped" {
				started += max(1, st.ScatterN)
			}
		}
		expected := float64(started) * float64(max(g.Total, len(g.Steps))) / float64(len(g.Steps))
		waiting := max(0, expected-float64(ended+running))
		out[g.Key] = int64((waiting*mean + partial) / float64(running))
	}
	return out
}

// Eta estimates how long the run still needs: the longest of its steps'
// estimates. `least` is true when steps are still to start, so the run needs
// at least that long; ok is false while a step in progress has no estimate
// (the others' would be far too low).
func (s *State) Eta(now int64) (ms int64, least, ok bool) {
	etas := s.Etas(now)
	for _, e := range etas {
		ms = max(ms, e)
	}
	for _, g := range s.LeafGroups() {
		_, has := etas[g.Key]
		switch {
		case has || g.End > 0:
		case len(g.Steps) == 0:
			least = true
		default:
			return 0, false, false
		}
	}
	return ms, least, len(etas) > 0
}

func (t *Task) runStart() int64 {
	if t.Running > 0 {
		return t.Running
	}
	return t.Start
}

// ranFor is how long a finished task ran (ms), without its wait in the
// queue where that is known.
func (t *Task) ranFor() int64 {
	if t.Usage != nil && t.Usage.WallSecs > 0 {
		return int64(t.Usage.WallSecs * 1000)
	}
	if t.End == 0 {
		return 0
	}
	return t.End - t.runStart()
}

// EtaText rounds an estimate to what it is worth: "35s", "4m", "1h10m".
func EtaText(ms int64) string {
	s := (ms + 999) / 1000
	switch {
	case s < 60:
		return fmt.Sprintf("%ds", max(5, (s+4)/5*5))
	case s < 3600:
		return fmt.Sprintf("%dm", (s+59)/60)
	default:
		m := (s/60 + 9) / 10 * 10
		return fmt.Sprintf("%dh%02dm", m/60, m%60)
	}
}
