// fleur-tui is the Fleur cockpit: a terminal view of a Fleur run. A running
// run is followed live through its control socket (and can be cancelled); a
// finished one is replayed from its recorded events.
//
//	fleur-tui [-w WORKDIR] [RUN]     (or: fleur watch)
//	fleur-tui [-w WORKDIR] -l        (or: fleur runs)
//
// RUN is a run name, id or unique id prefix (default: the most recent run).
package main

import (
	"flag"
	"fmt"
	"os"
	"time"

	tea "charm.land/bubbletea/v2"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
	"github.com/dfornika/fleur/tui/internal/ui"
)

// version is set when a release is built (scripts/package.sh).
var version = "dev"

func main() {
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

	var model ui.Model
	if c, err := fleur.Connect(run, "fleur-tui"); err == nil {
		defer c.Close()
		model = ui.New(run, c, nil)
	} else {
		// not running (or the socket is stale): replay what was recorded
		evs, err := fleur.ReadEvents(run.EventsFile())
		if err != nil {
			fail(fmt.Errorf("cannot read the events of run %s: %w", run.ID, err))
		}
		model = ui.New(run, nil, state.Fold(evs))
	}
	if _, err := tea.NewProgram(model, programOptions(os.Environ())...).Run(); err != nil {
		fail(err)
	}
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
