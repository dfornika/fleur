package fleur

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"time"
)

// Started is a run started in the background by Start.
type Started struct {
	Run     Run
	Workdir string
	log     string
	done    chan struct{} // closed when the process has exited
	code    int           // its exit status, once done
}

// ExitError is a run that ended before it began (bad inputs, a missing
// file, ...): the process's exit status and what it said.
type ExitError struct {
	Code   int
	Output string
}

func (e *ExitError) Error() string { return fmt.Sprintf("exit status %d", e.Code) }

// ErrInterrupted is returned by Start when its `stop` channel fired.
var ErrInterrupted = errors.New("interrupted")

// Start runs `cwl-runner` for the fleur subcommand cmd (run or rerun) with
// args, in a session of its own so that it outlives this process and its
// terminal, and waits until the run can be followed. cwl-runner names the
// run in a file (`--fleur-detached`). Its output (warnings, and how it
// ended) goes to run.log in the run's directory. Once `stop` receives,
// the process is ended instead, if the run has not started.
func Start(cmd string, args []string, stop <-chan os.Signal) (*Started, error) {
	runner, err := Runner()
	if err != nil {
		return nil, err
	}
	tmp, err := os.MkdirTemp("", "fleur-start-")
	if err != nil {
		return nil, err
	}
	defer os.Remove(tmp) // stays if the log could not be moved out of it
	s := &Started{log: filepath.Join(tmp, "run.log"), done: make(chan struct{})}
	info := filepath.Join(tmp, "started.json")
	log, err := os.Create(s.log)
	if err != nil {
		return nil, err
	}
	c := exec.Command(runner, append([]string{"--fleur-command=" + cmd, "--fleur-detached=" + info}, args...)...)
	c.Stdout, c.Stderr = log, log
	// as in a terminal: the output object goes to outputs.json
	c.Env = append(os.Environ(), "FLEUR_STDOUT_TTY=1")
	c.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	err = c.Start()
	log.Close() // the process has its own
	if err != nil {
		os.Remove(s.log)
		return nil, err
	}
	go func() {
		c.Wait()
		s.code = c.ProcessState.ExitCode()
		if s.code < 0 { // killed by a signal
			s.code = 1
		}
		close(s.done)
	}()

	var id string
	for {
		if id == "" {
			if b, err := os.ReadFile(info); err == nil {
				var i struct{ ID, Workdir string }
				if err := json.Unmarshal(b, &i); err != nil {
					return nil, err
				}
				id, s.Workdir = i.ID, i.Workdir
				os.Remove(info)
			}
		}
		if id != "" {
			if r, err := FindRun(s.Workdir, id); err == nil && (r.Live() || r.Status != "" || s.exited()) {
				s.Run = r
				if p := filepath.Join(r.Dir, "run.log"); os.Rename(s.log, p) == nil {
					s.log = p
				}
				return s, nil
			} else if err != nil && s.exited() {
				return nil, &ExitError{s.code, s.Output()}
			}
		} else if s.exited() {
			if _, err := os.Stat(info); err != nil {
				defer os.Remove(s.log)
				return nil, &ExitError{s.code, s.Output()}
			}
		}
		select {
		case <-stop:
			syscall.Kill(-c.Process.Pid, syscall.SIGTERM)
			<-s.done
			os.Remove(info)
			os.Remove(s.log)
			return nil, ErrInterrupted
		case <-time.After(50 * time.Millisecond):
		}
	}
}

func (s *Started) exited() bool {
	select {
	case <-s.done:
		return true
	default:
		return false
	}
}

// Output is what the process has printed.
func (s *Started) Output() string {
	b, _ := os.ReadFile(s.log)
	return string(b)
}

// Finished waits for the process of a run that has ended to exit (it still
// writes the outputs), and returns its exit status. ok is false if the run
// is still going.
func (s *Started) Finished() (code int, ok bool) {
	if r, err := FindRun(s.Workdir, s.Run.ID); err == nil && r.Status == "" && !s.exited() {
		return 0, false
	}
	<-s.done
	return s.code, true
}
