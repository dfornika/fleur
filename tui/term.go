package main

import (
	"os"
	"strings"

	tea "charm.land/bubbletea/v2"
	"github.com/charmbracelet/colorprofile"
)

// programOptions adapts Bubble Tea to the terminal in env.
//
// Bubble Tea picks its cursor commands from TERM, and for tmux and screen it
// includes some that older versions silently ignore, leaving text in the
// wrong place: tmux 2.7 (RHEL 8) knows neither HPA (CSI `) nor SD (CSI T).
// There, name a plain terminal instead, so that it uses only basic commands.
// Colours are still detected from the real environment.
func programOptions(env []string) []tea.ProgramOption {
	if !inMultiplexer(env) {
		return nil
	}
	return []tea.ProgramOption{
		tea.WithEnvironment(plainTerm(env)),
		tea.WithColorProfile(colorprofile.Detect(os.Stdout, env)),
	}
}

func inMultiplexer(env []string) bool {
	for _, kv := range env {
		k, v, _ := strings.Cut(kv, "=")
		switch k {
		case "TMUX", "STY":
			if v != "" {
				return true
			}
		case "TERM":
			if strings.HasPrefix(v, "tmux") || strings.HasPrefix(v, "screen") {
				return true
			}
		}
	}
	return false
}

// plainTerm is env with TERM=vt100.
func plainTerm(env []string) []string {
	out := make([]string, 0, len(env)+1)
	for _, kv := range env {
		if !strings.HasPrefix(kv, "TERM=") {
			out = append(out, kv)
		}
	}
	return append(out, "TERM=vt100")
}
