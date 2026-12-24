package main

import (
	"flag"
	"reflect"
	"testing"
)

func TestParseArgsTakesFlagsAnywhere(t *testing.T) {
	for _, args := range [][]string{{"-w", "/w", "brave"}, {"brave", "-w", "/w"}, {"brave", "-w=/w"}} {
		fs := flag.NewFlagSet("x", flag.PanicOnError)
		w := fs.String("w", "", "")
		if rest := parseArgs(fs, args); !reflect.DeepEqual(rest, []string{"brave"}) || *w != "/w" {
			t.Errorf("%v: got %v, -w %q", args, rest, *w)
		}
	}
}
