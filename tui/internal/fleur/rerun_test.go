package fleur

import (
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestRerunArgs(t *testing.T) {
	r := Run{ID: "abc"}
	if got := RerunArgs("/w", r, ""); !slices.Equal(got, []string{"-w", "/w", "--no-progress", "--rerun", "abc"}) {
		t.Error(got)
	}
	if got := RerunArgs("/w", r, "per/align"); !slices.Equal(got[len(got)-2:], []string{"--from", "per/align"}) {
		t.Error(got)
	}
}

// fakeRunner writes a cwl-runner stand-in: it records its arguments and
// working directory, then writes a finished run resuming the run it was
// given (or fails, with fail).
func fakeRunner(t *testing.T, workdir string, fail bool) {
	dir := t.TempDir()
	script := `#!/bin/sh
echo "$PWD $*" > "` + dir + `/args"
`
	if fail {
		script += "echo 'cwl-runner: run x was started in /elsewhere' >&2\nexit 2\n"
	} else {
		script += `d="` + workdir + `/.fleur/runs/new-run"
mkdir -p "$d"
echo '{"seq":1,"t":2000,"event":"run-start","data":{"name":"second","run-id":"new-run","resumed-from":{"run-id":"old-run","name":"first"}}}' > "$d/events.jsonl"
`
	}
	p := filepath.Join(dir, "cwl-runner")
	if err := os.WriteFile(p, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("FLEUR_CWL_RUNNER", p)
}

func TestRerun(t *testing.T) {
	workdir := t.TempDir()
	old := Run{ID: "old-run", Dir: filepath.Join(workdir, ".fleur", "runs", "old-run")}
	if err := os.MkdirAll(old.Dir, 0o755); err != nil {
		t.Fatal(err)
	}
	cwd := t.TempDir()

	fakeRunner(t, workdir, false)
	logPath, done, err := Rerun(workdir, old, cwd, "per/align")
	if err != nil {
		t.Fatal(err)
	}
	nr, err := WaitForRerun(workdir, old.ID, logPath, done, 10*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if nr.ID != "new-run" || nr.Name != "second" || nr.ResumedFrom != "old-run" {
		t.Errorf("found %+v", nr)
	}
	args, _ := os.ReadFile(filepath.Join(filepath.Dir(os.Getenv("FLEUR_CWL_RUNNER")), "args"))
	if want := cwd + " -w " + workdir + " --no-progress --rerun old-run --from per/align"; strings.TrimSpace(string(args)) != want {
		t.Errorf("ran %q, want %q", args, want)
	}

	fakeRunner(t, workdir, true)
	logPath, done, err = Rerun(workdir, old, cwd, "")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := WaitForRerun(workdir, old.ID, logPath, done, 10*time.Second); err == nil ||
		!strings.Contains(err.Error(), "was started in /elsewhere") {
		t.Errorf("a failing rerun: %v", err)
	}
}
