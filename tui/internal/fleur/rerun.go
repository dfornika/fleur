package fleur

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

// Connect dials a live run's socket and subscribes to its whole event
// stream.
func Connect(run Run, client string) (*Client, error) {
	if !run.Live() {
		return nil, fmt.Errorf("not running")
	}
	c, err := Dial(run.Socket)
	if err != nil {
		return nil, err
	}
	if h, err := c.Hello(client); err != nil || h.Version < 1 {
		c.Close()
		return nil, fmt.Errorf("handshake failed: %v", err)
	}
	if err := c.Subscribe(0); err != nil {
		c.Close()
		return nil, err
	}
	return c, nil
}

// Runner is the cwl-runner command: $FLEUR_CWL_RUNNER, else cwl-runner on
// the PATH.
func Runner() (string, error) {
	if r := os.Getenv("FLEUR_CWL_RUNNER"); r != "" {
		return r, nil
	}
	p, err := exec.LookPath("cwl-runner")
	if err != nil {
		return "", errors.New("cwl-runner not found (put it on the PATH or set FLEUR_CWL_RUNNER)")
	}
	return p, nil
}

// RerunArgs is the command line that runs `run` again, resumed from it
// (`cwl-runner --rerun`); `from` (a step glob, optional) runs that step
// again even if unchanged.
func RerunArgs(workdir string, run Run, from string) []string {
	args := []string{"-w", workdir, "--no-progress", "--rerun", run.ID}
	if from != "" {
		args = append(args, "--from", from)
	}
	return args
}

// Rerun starts `cwl-runner --rerun` for `run` in `cwd` (the directory the
// run was started in), detached from this process so the run outlives the
// TUI. Its stdout and stderr go to rerun-<time>.log in the run's directory.
// It returns the log's path and a channel that gets the process's exit.
func Rerun(workdir string, run Run, cwd, from string) (string, <-chan error, error) {
	runner, err := Runner()
	if err != nil {
		return "", nil, err
	}
	logPath := filepath.Join(run.Dir, "rerun-"+time.Now().Format("20060102-150405")+".log")
	log, err := os.Create(logPath)
	if err != nil {
		return "", nil, err
	}
	cmd := exec.Command(runner, RerunArgs(workdir, run, from)...)
	cmd.Dir = cwd
	cmd.Stdout, cmd.Stderr = log, log
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := cmd.Start(); err != nil {
		log.Close()
		return "", nil, err
	}
	done := make(chan error, 1)
	go func() { done <- cmd.Wait(); log.Close() }()
	return logPath, done, nil
}

// WaitForRerun waits for the run that resumes `oldID` to appear in workdir
// with a control socket (or to finish), up to `timeout`. If the process
// exits first without starting one, the error carries the log's last line.
func WaitForRerun(workdir, oldID, logPath string, done <-chan error, timeout time.Duration) (Run, error) {
	known := map[string]bool{}
	if runs, err := Runs(workdir); err == nil {
		for _, r := range runs {
			if r.ResumedFrom == oldID {
				known[r.ID] = true
			}
		}
	}
	deadline := time.Now().Add(timeout)
	exited := false
	for time.Now().Before(deadline) {
		runs, _ := Runs(workdir)
		for i := len(runs) - 1; i >= 0; i-- {
			if r := runs[i]; r.ResumedFrom == oldID && !known[r.ID] && (r.Live() || exited) {
				return r, nil
			}
		}
		if exited {
			return Run{}, fmt.Errorf("rerun failed: %s", lastLine(logPath))
		}
		select {
		case <-done:
			exited = true // one more look: it may have run and finished already
		case <-time.After(200 * time.Millisecond):
		}
	}
	return Run{}, fmt.Errorf("the rerun did not start in %s (see %s)", timeout, logPath)
}

func lastLine(path string) string {
	f, err := os.Open(path)
	if err != nil {
		return path
	}
	defer f.Close()
	last := ""
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		if l := strings.TrimSpace(sc.Text()); l != "" {
			last = l
		}
	}
	if last == "" {
		return "no output (see " + path + ")"
	}
	return last
}
