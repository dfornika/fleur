// snapshot renders frames of the cockpit from recorded runs into one HTML
// page (ANSI colours as CSS), for docs and screenshots:
//
//	go run ./cmd/snapshot -o frames.html \
//	  'Title|path/to/events.jsonl|UPTO_SEQ|TASK_LABEL|MODE|confirm|FILTER|open|sample|QUERY|TAB'
//
// UPTO_SEQ 0 = all events; MODE is the header label (live/replay);
// "confirm" shows the cancel prompt; FILTER is a task filter (all, active,
// failed, done); "open" unfolds every task group; "sample" groups tasks by
// sample; QUERY is a search; TAB a detail pane tab (optional).
package main

import (
	"flag"
	"fmt"
	"html"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/fleur-cwl/fleur/tui/internal/fleur"
	"github.com/fleur-cwl/fleur/tui/internal/state"
	"github.com/fleur-cwl/fleur/tui/internal/ui"
)

var palette = []string{"#1d1f21", "#cc6666", "#7fb069", "#e6b450", "#6699cc", "#b294bb", "#5fb3b3", "#c5c8c6",
	"#707880", "#ff7b72", "#98c379", "#f0c674", "#81a2be", "#c397d8", "#8abeb7", "#ffffff"}

// the terminal's own colours
var defaultFg, defaultBg = "#c5c8c6", "#1d1f21"

var sgr = regexp.MustCompile(`\x1b\[([0-9;:]*)m|\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07]*\x07`)

// toHTML converts SGR-coloured text to HTML spans.
func toHTML(s string) string {
	var b strings.Builder
	fg, bgc := "", "" // CSS colours, "" = the default
	bold, faint, rev, under := false, false, false, false
	open := false
	last := 0
	flush := func(text string) {
		if text == "" {
			return
		}
		if open {
			b.WriteString("</span>")
			open = false
		}
		color, bg := defaultFg, bgc
		if fg != "" {
			color = fg
		}
		if rev {
			color, bg = defaultBg, color
		}
		style := "color:" + color
		if bg != "" {
			style += ";background:" + bg
		}
		if bold {
			style += ";font-weight:bold"
		}
		if faint {
			style += ";opacity:.6"
		}
		if under {
			style += ";text-decoration:underline"
		}
		b.WriteString(`<span style="` + style + `">`)
		open = true
		b.WriteString(html.EscapeString(text))
	}
	for _, loc := range sgr.FindAllStringSubmatchIndex(s, -1) {
		flush(s[last:loc[0]])
		last = loc[1]
		if loc[2] < 0 {
			continue // not SGR
		}
		params := strings.FieldsFunc(s[loc[2]:loc[3]], func(r rune) bool { return r == ';' || r == ':' })
		if len(params) == 0 {
			params = []string{"0"}
		}
		for i := 0; i < len(params); i++ {
			n, _ := strconv.Atoi(params[i])
			switch {
			case n == 0:
				fg, bgc, bold, faint, rev, under = "", "", false, false, false, false
			case n == 1:
				bold = true
			case n == 2:
				faint = true
			case n == 4:
				under = true
			case n == 7:
				rev = true
			case n == 22:
				bold, faint = false, false
			case n == 24:
				under = false
			case n == 27:
				rev = false
			case n >= 30 && n <= 37:
				fg = palette[n-30]
			case n == 39:
				fg = ""
			case n >= 90 && n <= 97:
				fg = palette[n-90+8]
			case n == 49:
				bgc = ""
			case (n == 38 || n == 48) && i+4 < len(params) && params[i+1] == "2":
				r, _ := strconv.Atoi(params[i+2])
				g, _ := strconv.Atoi(params[i+3])
				b, _ := strconv.Atoi(params[i+4])
				if c := fmt.Sprintf("#%02x%02x%02x", r, g, b); n == 38 {
					fg = c
				} else {
					bgc = c
				}
				i += 4
			case n == 38 && i+2 < len(params) && params[i+1] == "5":
				c, _ := strconv.Atoi(params[i+2])
				if c < 16 {
					fg = palette[c]
				}
				i += 2
			}
		}
	}
	flush(s[last:])
	if open {
		b.WriteString("</span>")
	}
	return b.String()
}

func main() {
	out := flag.String("o", "frames.html", "output HTML file")
	width := flag.Int("width", 100, "terminal columns")
	height := flag.Int("height", 30, "terminal rows")
	light := flag.Bool("light", false, "the theme for a light background")
	flag.Parse()
	if *light {
		defaultFg, defaultBg = "#24292f", "#ffffff"
	}

	var page strings.Builder
	page.WriteString(`<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>fleur-tui frames</title><style>
body{background:#111;color:#ddd;font-family:system-ui,sans-serif;margin:16px}
h2{font-size:15px;font-weight:600;margin:24px 0 8px}
pre{background:` + defaultBg + `;padding:12px;border-radius:8px;overflow-x:auto;font:12px/1.25 ui-monospace,Menlo,Consolas,monospace}
</style><h1 style="font-size:18px">fleur-tui · rendered frames</h1>
<p style="font-size:13px;opacity:.7">Each frame is the TUI's own View() for a recorded run, at the stated point in its event stream.</p>`)
	for _, spec := range flag.Args() {
		f := strings.Split(spec, "|")
		for len(f) < 11 {
			f = append(f, "")
		}
		evs, err := fleur.ReadEvents(f[1])
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		upto, _ := strconv.Atoi(f[2])
		if upto > 0 && upto < len(evs) {
			evs = evs[:upto]
		}
		st := state.Fold(evs)
		frame := ui.Snapshot(fleur.Run{Name: st.Run.Name}, st, ui.SnapshotOptions{
			Width: *width, Height: *height, Now: time.UnixMilli(st.Updated + 400),
			Mode: f[4], Select: f[3], ConfirmCancel: f[5] == "confirm",
			Light: *light, Filter: f[6], Open: f[7] == "open", BySample: f[8] == "sample", Query: f[9], Tab: f[10]})
		page.WriteString("<h2>" + html.EscapeString(f[0]) + "</h2><pre>" + toHTML(frame) + "</pre>\n")
	}
	if err := os.WriteFile(*out, []byte(page.String()), 0o644); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
