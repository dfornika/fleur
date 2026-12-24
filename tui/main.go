// fleur-tui is the Fleur cockpit: a terminal view of a Fleur run. A running
// run is followed live through its control socket (and can be cancelled); a
// finished one is replayed from its recorded events.
//
//	fleur-tui [-w WORKDIR] [RUN]
//
// RUN is a run name, id or unique id prefix (default: the most recent run).
package main

import (
	"flag"
	"fmt"
	"os"

	tea "charm.land/bubbletea/v2"

	"github.com/dfornika/fleur/tui/internal/fleur"
	"github.com/dfornika/fleur/tui/internal/state"
	"github.com/dfornika/fleur/tui/internal/ui"
)

// version is set when a release is built (scripts/package.sh).
var version = "dev"

func main() {
	workdir := flag.String("w", defaultWorkdir(), "Fleur work directory (default $FLEUR_WORKDIR, else ./work)")
	list := flag.Bool("l", false, "list the runs in the work directory and exit")
	showVersion := flag.Bool("version", false, "show the version and exit")
	flag.Usage = func() {
		fmt.Fprintf(os.Stderr, "usage: fleur-tui [-w WORKDIR] [-l] [RUN]\n\n"+
			"Follow a running Fleur run live, or replay a finished one.\n"+
			"RUN is a run name, id or id prefix (default: the most recent run).\n\n")
		flag.PrintDefaults()
	}
	flag.Parse()

	if *showVersion {
		fmt.Println("fleur-tui", version)
		return
	}

	if *list {
		runs, err := fleur.Runs(*workdir)
		if err != nil {
			fail(err)
		}
		for _, r := range runs {
			live := ""
			if r.Live() {
				live = "  (running)"
			}
			fmt.Printf("%-24s %s%s\n", r.Name, r.ID, live)
		}
		return
	}

	run, err := fleur.FindRun(*workdir, flag.Arg(0))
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

func defaultWorkdir() string {
	if w := os.Getenv("FLEUR_WORKDIR"); w != "" {
		return w
	}
	return "work"
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "fleur-tui:", err)
	os.Exit(1)
}
