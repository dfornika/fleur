package ui

import (
	"strings"
	"testing"
	"time"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
)

func TestRunList(t *testing.T) {
	start := time.Date(2026, 12, 24, 13, 5, 0, 0, time.Local).UnixMilli()
	out := RunList([]fleur.Run{
		{ID: "0123456789", Name: "brave_curie", Start: start, End: start + 90000, Status: "failed", Executed: 3, Cached: 2},
		{ID: "abc", Name: "x", Start: start, Socket: "s"},
		{ID: "killed-run", Name: "y", Start: start},
	}, time.UnixMilli(start+5000))
	want := []string{
		"NAME         STATUS   STARTED           TOOK   TASKS            ID",
		"brave_curie  failed   2026-12-24 13:05  1m30s  3 ran, 2 reused  01234567",
		"x            running  2026-12-24 13:05  5.0s                    abc",
		"y            stopped  2026-12-24 13:05                          killed-r",
	}
	if got := strings.Split(strings.TrimSpace(out), "\n"); strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Errorf("got:\n%s\nwant:\n%s", out, strings.Join(want, "\n"))
	}
}
