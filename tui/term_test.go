package main

import (
	"slices"
	"testing"
)

func TestInMultiplexer(t *testing.T) {
	for _, c := range []struct {
		env  []string
		want bool
	}{
		{[]string{"TERM=xterm-256color"}, false},
		{[]string{"TERM=xterm-256color", "TMUX="}, false},
		{[]string{"TERM=xterm-256color", "TMUX=/tmp/tmux-1/default,1,0"}, true},
		{[]string{"TERM=screen-256color"}, true},
		{[]string{"TERM=tmux-256color"}, true},
		{[]string{"TERM=xterm", "STY=1.pts"}, true},
	} {
		if got := inMultiplexer(c.env); got != c.want {
			t.Errorf("inMultiplexer(%v) = %v", c.env, got)
		}
	}
}

func TestPlainTerm(t *testing.T) {
	got := plainTerm([]string{"TERM=screen-256color", "TERM_PROGRAM=tmux", "HOME=/h"})
	if want := []string{"TERM_PROGRAM=tmux", "HOME=/h", "TERM=vt100"}; !slices.Equal(got, want) {
		t.Errorf("got %v, want %v", got, want)
	}
}
