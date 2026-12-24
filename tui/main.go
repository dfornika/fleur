// fleur-tui is the Fleur cockpit: a terminal view of a Fleur run. A running
// run is followed live through its control socket (and can be cancelled); a
// finished one is replayed from its recorded events.
//
//	fleur-tui [-w WORKDIR] [RUN]     (or: fleur watch)
//	fleur-tui [-w WORKDIR] -l        (or: fleur runs)
//	fleur-tui -start run|rerun ARGS  (fleur run|rerun --watch ARGS)
//
// RUN is a run name, id or unique id prefix (default: the most recent run).
package main

import (
	"errors"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	tea "charm.land/bubbletea/v2"
	"github.com/charmbracelet/x/term"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
	"github.com/fleur-cwl/fleur/tui/internal/state"
	"github.com/fleur-cwl/fleur/tui/internal/ui"
)

// version is set when a release is built (scripts/package.sh).
var version = "dev"

func main() {
	if len(os.Args) > 2 && os.Args[1] == "-start" {
		os.Exit(start(os.Args[2], os.Args[3:]))
	}
	workdir := defaultWorkdir()
	flag.StringVar(&workdir, "w", workdir, "work directory (default $FLEUR_WORKDIR, else ./work)")
	flag.StringVar(&workdir, "workdir", workdir, "the same as -w")
	list := flag.Bool("l", false, "list the runs in the work directory and exit")
	showVersion := flag.Bool("version", false, "show the version and exit")
	flag.Usage = func() {
		fmt.Fprintf(os.Stderr, "usage: fleur-tui [-w WORKDIR] [-l] [RUN]\n\n"+
			"Follow a running Fleur run live, or replay a finished one.\n"+
			"RUN is a run name, id or id prefix (default: the most recent run).\n\n")
		flag.PrintDefaults()
	}
	args := parseArgs(flag.CommandLine, os.Args[1:])
	if len(args) > 1 || *list && len(args) > 0 {
		fail(fmt.Errorf("unexpected argument %q", args[len(args)-1]))
	}
	ref := ""
	if len(args) == 1 {
		ref = args[0]
	}

	if *showVersion {
		fmt.Println("fleur-tui", version)
		return
	}

	if *list {
		runs, err := fleur.Runs(workdir)
		if err != nil {
			fail(err)
		}
		fmt.Print(ui.RunList(runs, time.Now()))
		return
	}

	run, err := fleur.FindRun(workdir, ref)
	if err != nil {
		fail(err)
	}

	if err := show(run, false); err != nil {
		fail(err)
	}
}

// show is the terminal view of run, until the user leaves it. started: the
// run was started for this view.
func show(run fleur.Run, started bool) error {
	var model ui.Model
	if c, err := fleur.Connect(run, "fleur-tui"); err == nil {
		defer c.Close()
		model = ui.New(run, c, nil)
	} else {
		// not running (or the socket is stale): replay what was recorded
		evs, err := fleur.ReadEvents(run.EventsFile())
		if err != nil {
			return fmt.Errorf("cannot read the events of run %s: %w", run.ID, err)
		}
		model = ui.New(run, nil, state.Fold(evs))
	}
	if started {
		model = model.Started()
	}
	_, err := tea.NewProgram(model, programOptions(os.Environ())...).Run()
	return err
}

// start is `fleur run --watch`: start the run in the background, show it,
// and say how it ended or how to get back to it. Returns the exit status.
func start(cmd string, args []string) int {
	if !term.IsTerminal(os.Stdin.Fd()) || !term.IsTerminal(os.Stdout.Fd()) {
		fmt.Fprintln(os.Stderr, "fleur: --watch needs a terminal; leave it out when redirecting the output")
		return 2
	}
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM, syscall.SIGHUP)
	fmt.Fprint(os.Stderr, "starting…")
	s, err := fleur.Start(cmd, args, stop)
	signal.Stop(stop)
	fmt.Fprint(os.Stderr, "\r         \r")
	var early *fleur.ExitError
	switch {
	case errors.As(err, &early):
		fmt.Fprint(os.Stderr, early.Output)
		return early.Code
	case errors.Is(err, fleur.ErrInterrupted):
		return 130
	case err != nil:
		fail(err)
	}
	if err := show(s.Run, true); err != nil {
		fmt.Fprintln(os.Stderr, "fleur:", err)
	}
	code, finished := s.Finished()
	if !finished {
		fmt.Printf("%s is still running. To come back to it: %s\n", s.Run.Name, watchCommand(s))
		return 0
	}
	fmt.Fprint(os.Stderr, s.Output())
	if code == 0 {
		fmt.Printf("%s succeeded\n", s.Run.Name)
	}
	return code
}

// watchCommand is the command that shows s's run again, from here.
func watchCommand(s *fleur.Started) string {
	cmd := "fleur watch "
	if w, err := filepath.Abs(defaultWorkdir()); err != nil || w != s.Workdir {
		cmd += "-w '" + strings.ReplaceAll(s.Workdir, "'", `'\''`) + "' "
	}
	return cmd + s.Run.Name
}

// parseArgs parses flags before and after the other arguments (package flag
// stops at the first one), and returns those.
func parseArgs(fs *flag.FlagSet, args []string) []string {
	var rest []string
	for {
		fs.Parse(args) // exits on an error
		if fs.NArg() == 0 {
			return rest
		}
		rest, args = append(rest, fs.Arg(0)), fs.Args()[1:]
	}
}

func defaultWorkdir() string {
	if w := os.Getenv("FLEUR_WORKDIR"); w != "" {
		return w
	}
	return "work"
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "fleur:", err)
	os.Exit(1)
}
