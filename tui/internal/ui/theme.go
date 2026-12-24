package ui

import (
	"strings"

	"charm.land/lipgloss/v2"
	"github.com/charmbracelet/colorprofile"

	"github.com/fleur-cwl/fleur/tui/internal/state"
)

// palette is the theme's colours for one terminal background. They are
// given in full; Bubble Tea reduces them to what the terminal can show (as
// in tmux without true colour).
type palette struct {
	accent, link, muted, border, track, selBg, selFg string
	status                                           map[string]string
}

var darkPalette = palette{
	accent: "#F5B83D", link: "#6CB6F0", muted: "#8B93A7", border: "#4C566A", track: "#4C566A",
	selBg: "#323C55", selFg: "#FFFFFF",
	status: map[string]string{
		"running": "#F5B83D", "submitted": "#7AA2D6", "queued": "#7AA2D6", "waiting": "#7AA2D6",
		"succeeded": "#8CC265", "done": "#8CC265", "cached": "#5CC2B8", "skipped": "#8B93A7",
		"failed": "#F0716B", "cancelled": "#8B93A7", "retried": "#C08BE0", "pending": "#6B7488",
		"starting": "#7AA2D6",
	},
}

var lightPalette = palette{
	accent: "#A86200", link: "#1F6FB5", muted: "#667085", border: "#B4BBC8", track: "#C4CAD6",
	selBg: "#DCE4F5", selFg: "#111827",
	status: map[string]string{
		"running": "#A86200", "submitted": "#3A6EA5", "queued": "#3A6EA5", "waiting": "#3A6EA5",
		"succeeded": "#3B7F2B", "done": "#3B7F2B", "cached": "#13756F", "skipped": "#667085",
		"failed": "#C8322B", "cancelled": "#667085", "retried": "#8746B0", "pending": "#8A93A5",
		"starting": "#3A6EA5",
	},
}

// The styles, set by applyTheme (from the event loop only).
var (
	bold = lipgloss.NewStyle().Bold(true)

	dim, title, head, selSty, pill, linkSty, buttonSty, borderSty, trackSty lipgloss.Style

	statusSty map[string]lipgloss.Style
)

func init() { applyTheme(true, true) }

// applyTheme sets the styles for a dark or light background. Without at
// least 256 colours (rich false) selections use reverse video, as a
// background tint may be invisible or absent.
func applyTheme(dark, rich bool) {
	p := lightPalette
	if dark {
		p = darkPalette
	}
	fg := func(c string) lipgloss.Style { return lipgloss.NewStyle().Foreground(lipgloss.Color(c)) }
	dim, title, head = fg(p.muted), fg(p.accent).Bold(true), fg(p.accent).Bold(true)
	linkSty, buttonSty = fg(p.link).Underline(true), fg(p.link)
	borderSty, trackSty = fg(p.border), fg(p.track)
	selSty = fg(p.selFg).Background(lipgloss.Color(p.selBg)).Bold(true)
	pill = fg(p.accent).Background(lipgloss.Color(p.selBg)).Bold(true)
	if !rich {
		selSty = lipgloss.NewStyle().Reverse(true)
		pill = selSty
	}
	statusSty = map[string]lipgloss.Style{}
	for st, c := range p.status {
		statusSty[st] = fg(c)
	}
}

// richProfile: the terminal has 256 colours or more.
func richProfile(p colorprofile.Profile) bool { return p >= colorprofile.ANSI256 }

func colored(status, s string) string { return statusSty[status].Render(s) }

// blanks look alike and are one cell wide each: space, no-break space, en
// space, figure space.
var blanks = [4]string{" ", "\u00a0", "\u2002", "\u2007"}

// rowPadding is the blank cell inside each border of a pane's row i, a
// different pair for each of 16 rows. When lines move up or down (folding,
// scrolling), Bubble Tea recognises them by their text and has the terminal
// scroll part of the screen, which leaves blank or misplaced rows in some
// terminals (Windows Terminal: github.com/microsoft/terminal/issues/19016).
// It cannot be told not to for a program running on another system, as over
// SSH; but lines that differ by row are not recognised, so it redraws them.
func rowPadding(i int) (left, right string) {
	return blanks[i%4], blanks[i/4%4]
}

// pane draws a rounded box `w` cells wide around n lines, with the first
// line of `content` set into the top border as its title.
func pane(content string, w, n int) string {
	ttl, body, _ := strings.Cut(content, "\n")
	inner := w - 4
	ttl = truncANSI(ttl, inner-2)
	b := borderSty.Render
	var out strings.Builder
	out.WriteString(b("╭─") + " " + ttl + " " +
		b(strings.Repeat("─", max(0, w-5-lipgloss.Width(ttl)))+"╮") + "\n")
	for i, l := range strings.Split(fit(body, n, inner), "\n") {
		left, right := rowPadding(i)
		out.WriteString(b("│") + left + padR(l, inner) + right + b("│") + "\n")
	}
	out.WriteString(b("╰" + strings.Repeat("─", w-2) + "╯"))
	return out.String()
}

// barStatuses are the parts of a progress bar, in order; what is left
// (waiting or not started) is the track.
var barStatuses = []string{"done", "skipped", "failed", "cancelled", "running"}

// barCells splits a bar of w cells over `total` runs by status. It is only
// full once every run is counted, and a failure always shows.
func barCells(w, total int, counts map[string]int) map[string]int {
	out := map[string]int{}
	if total <= 0 {
		return out
	}
	cum, at := 0, 0
	for _, st := range barStatuses {
		cum += counts[st]
		end := min(w, cum*w/total)
		if st == "failed" && counts[st] > 0 {
			end = min(w, max(end, at+1))
		}
		if end > at {
			out[st], at = end-at, end
		}
	}
	return out
}

func bar(w, total int, counts map[string]int) string {
	cells := barCells(w, total, counts)
	var b strings.Builder
	used := 0
	for _, st := range barStatuses {
		if n := cells[st]; n > 0 {
			b.WriteString(colored(st, strings.Repeat("━", n)))
			used += n
		}
	}
	return b.String() + trackSty.Render(strings.Repeat("─", w-used))
}

// overall is the whole run's progress as a bar's counts: every step weighs
// the same, a scattered step by the share of its runs in each status.
func overall(st *state.State) (counts map[string]int, total int) {
	const unit = 1000
	counts = map[string]int{}
	for _, g := range st.LeafGroups() {
		total += unit
		c, n := g.Progress()
		if n == 0 {
			continue
		}
		for s, k := range c {
			counts[s] += k * unit / n
		}
	}
	if st.Run.Status == "succeeded" { // no rounding left over
		return map[string]int{"done": 1}, 1
	}
	return counts, total
}
