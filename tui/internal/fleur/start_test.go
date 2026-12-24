package fleur

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

// startRunner is a cwl-runner stand-in for Start: it runs body with $info
// set to the --fleur-detached file and $W to workdir.
func startRunner(t *testing.T, workdir, body string) {
	p := filepath.Join(t.TempDir(), "cwl-runner")
	script := "#!/bin/sh\ninfo=${2#--fleur-detached=}; W='" + workdir + "'; d=$W/.fleur/runs/r1\n" + body
	if err := os.WriteFile(p, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("FLEUR_CWL_RUNNER", p)
}

const begins = `mkdir -p $d
echo '{"seq":1,"t":1,"event":"run-start","data":{"name":"brave","run-id":"r1"}}' > $d/events.jsonl
echo '{"socket":"/nowhere"}' > $d/control.json
echo "args: $1 $3 $4"
echo "{\"id\":\"r1\",\"workdir\":\"$W\"}" > $info.tmp; mv $info.tmp $info
`

const ends = `echo '{"seq":2,"t":9,"event":"run-summary","data":{"status":"failed"}}' >> $d/events.jsonl
rm $d/control.json; echo "it failed"; exit 1
`

func TestStartFollowsTheRunToItsEnd(t *testing.T) {
	w := t.TempDir()
	startRunner(t, w, begins+"while [ ! -e $W/go ]; do sleep 0.02; done\n"+ends)
	s, err := Start("run", []string{"a b", "-x"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if s.Run.Name != "brave" || s.Workdir != w {
		t.Errorf("started %+v in %s", s.Run, s.Workdir)
	}
	if _, ok := s.Finished(); ok {
		t.Error("it is still running")
	}
	os.WriteFile(filepath.Join(w, "go"), nil, 0o644)
	<-s.done
	if code, ok := s.Finished(); !ok || code != 1 {
		t.Errorf("finished: %v %v, want 1 true", code, ok)
	}
	if got := s.Output(); got != "args: --fleur-command=run a b -x\nit failed\n" {
		t.Errorf("output %q", got)
	}
}

func TestStartReportsARunThatNeverBegan(t *testing.T) {
	startRunner(t, t.TempDir(), "echo 'fleur run: missing required input: --n' >&2; exit 2\n")
	_, err := Start("run", nil, nil)
	var e *ExitError
	if !errors.As(err, &e) || e.Code != 2 || !strings.Contains(e.Output, "missing required input") {
		t.Errorf("got %v", err)
	}
}

func TestStartCanBeInterrupted(t *testing.T) {
	startRunner(t, t.TempDir(), "sleep 30\n")
	stop := make(chan os.Signal, 1)
	stop <- syscall.SIGINT
	t0 := time.Now()
	if _, err := Start("run", nil, stop); !errors.Is(err, ErrInterrupted) || time.Since(t0) > 5*time.Second {
		t.Errorf("got %v after %s", err, time.Since(t0))
	}
}
