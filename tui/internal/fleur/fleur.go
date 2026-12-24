// Package fleur talks to Fleur runs: it finds a run in a work directory's
// history, reads its recorded events, and connects to a live run's control
// socket (the protocol in docs/protocol.md: JSON-RPC 2.0, one JSON object per
// line, over a Unix socket).
package fleur

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

// ProtocolVersion is the newest protocol version this client speaks.
const ProtocolVersion = 1

// Event is one recorded run event (fleur.events).
type Event struct {
	Seq   int64          `json:"seq"`
	T     int64          `json:"t"`
	Event string         `json:"event"`
	Data  map[string]any `json:"data"`
}

// Run is a run found in a work directory's history.
type Run struct {
	ID    string // run (session) id
	Name  string // generated name, e.g. "brave_curie" ("" if unknown)
	Dir   string // <workdir>/.fleur/runs/<id>
	Start int64  // epoch ms of its first event (0 if unknown)
	// ResumedFrom is the id of the run it resumed ("" if none)
	ResumedFrom string
	// From its run-summary event, once it has ended (Status "" if it has
	// not, or was killed before it could say)
	Status, Error    string
	End              int64
	Executed, Cached int
	Socket           string // control socket path if the run is live, else ""
}

// EventsFile is the run's recorded events.
func (r Run) EventsFile() string { return filepath.Join(r.Dir, "events.jsonl") }

// Live reports whether the run has a control socket (control.json exists).
func (r Run) Live() bool { return r.Socket != "" }

// Runs lists the runs recorded in workdir, oldest first.
func Runs(workdir string) ([]Run, error) {
	dirs, err := os.ReadDir(filepath.Join(workdir, ".fleur", "runs"))
	if err != nil {
		return nil, noRuns(workdir, err)
	}
	var runs []Run
	for _, d := range dirs {
		if !d.IsDir() {
			continue
		}
		r := Run{ID: d.Name(), Dir: filepath.Join(workdir, ".fleur", "runs", d.Name())}
		if ev, err := firstEvent(r.EventsFile()); err == nil && ev.Event == "run-start" {
			r.Name, _ = ev.Data["name"].(string)
			r.Start = ev.T
			if rf, ok := ev.Data["resumed-from"].(map[string]any); ok {
				r.ResumedFrom, _ = rf["run-id"].(string)
			}
		}
		if ev, ok := lastSummary(r.EventsFile()); ok {
			r.Status, _ = ev.Data["status"].(string)
			r.Error, _ = ev.Data["error"].(string)
			r.End = ev.T
			n, _ := ev.Data["executed"].(float64)
			c, _ := ev.Data["cached"].(float64)
			r.Executed, r.Cached = int(n), int(c)
		}
		if b, err := os.ReadFile(filepath.Join(r.Dir, "control.json")); err == nil {
			var c struct {
				Socket string `json:"socket"`
			}
			if json.Unmarshal(b, &c) == nil {
				r.Socket = c.Socket
			}
		}
		runs = append(runs, r)
	}
	sort.SliceStable(runs, func(i, j int) bool { return runs[i].Start < runs[j].Start })
	return runs, nil
}

// noRuns explains why the runs of workdir could not be listed.
func noRuns(workdir string, err error) error {
	if errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("no Fleur runs in %s (use -w for another work directory)", workdir)
	}
	return fmt.Errorf("cannot list the runs in %s: %w", workdir, err)
}

// FindRun finds a run in workdir: ref "" is the most recent one, otherwise a
// run name, a run id, or a unique id prefix (as `--resume` takes).
func FindRun(workdir, ref string) (Run, error) {
	runs, err := Runs(workdir)
	if err != nil {
		return Run{}, err
	}
	if len(runs) == 0 {
		return Run{}, fmt.Errorf("no Fleur runs in %s", workdir)
	}
	if ref == "" {
		return runs[len(runs)-1], nil
	}
	var byPrefix []Run
	for i := len(runs) - 1; i >= 0; i-- {
		r := runs[i]
		if r.Name == ref || r.ID == ref {
			return r, nil
		}
		if strings.HasPrefix(r.ID, ref) {
			byPrefix = append(byPrefix, r)
		}
	}
	if len(byPrefix) == 1 {
		return byPrefix[0], nil
	}
	return Run{}, fmt.Errorf("no run %q in %s", ref, workdir)
}

// lastSummary is the run-summary event near the end of an events file
// (read from its last 256 KiB only: the summary is among the last events).
func lastSummary(path string) (Event, bool) {
	f, err := os.Open(path)
	if err != nil {
		return Event{}, false
	}
	defer f.Close()
	const tail = 256 * 1024
	if fi, err := f.Stat(); err == nil && fi.Size() > tail {
		f.Seek(fi.Size()-tail, io.SeekStart)
	}
	b, err := io.ReadAll(f)
	if err != nil {
		return Event{}, false
	}
	lines := strings.Split(string(b), "\n")
	for i := len(lines) - 1; i >= 0; i-- {
		if !strings.Contains(lines[i], `"run-summary"`) {
			continue
		}
		var ev Event
		if json.Unmarshal([]byte(lines[i]), &ev) == nil && ev.Event == "run-summary" {
			return ev, true
		}
	}
	return Event{}, false
}

func firstEvent(path string) (Event, error) {
	f, err := os.Open(path)
	if err != nil {
		return Event{}, err
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1024*1024), 64*1024*1024)
	if !sc.Scan() {
		return Event{}, errors.New("no events")
	}
	var ev Event
	err = json.Unmarshal(sc.Bytes(), &ev)
	return ev, err
}

// ReadEvents reads a run's events.jsonl. A torn last line (a run killed
// mid-write) is skipped, as fleur.events/read-events does.
func ReadEvents(path string) ([]Event, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var evs []Event
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1024*1024), 64*1024*1024)
	for sc.Scan() {
		var ev Event
		if json.Unmarshal(sc.Bytes(), &ev) == nil {
			evs = append(evs, ev)
		}
	}
	return evs, sc.Err()
}

// ---------------------------------------------------------------------------
// Control socket client
// ---------------------------------------------------------------------------

// RPCError is a JSON-RPC error response.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string { return fmt.Sprintf("%s (%d)", e.Message, e.Code) }

type message struct {
	ID     *int64          `json:"id,omitempty"`
	Method string          `json:"method,omitempty"`
	Result json.RawMessage `json:"result,omitempty"`
	Error  *RPCError       `json:"error,omitempty"`
	Params json.RawMessage `json:"params,omitempty"`
}

// Client is a connection to a live run's control socket.
type Client struct {
	conn    net.Conn
	mu      sync.Mutex // guards writes, nextID and pending
	nextID  int64
	pending map[int64]chan message
	events  chan Event
}

// Dial connects to a run's control socket. Events from `Subscribe` arrive on
// Events(), which is closed when the connection ends (e.g. the run finished).
func Dial(socket string) (*Client, error) {
	conn, err := net.Dial("unix", socket)
	if err != nil {
		return nil, err
	}
	c := &Client{conn: conn, pending: map[int64]chan message{}, events: make(chan Event)}
	in := make(chan Event, 1024)
	go pump(in, c.events)
	go c.readLoop(in)
	return c, nil
}

// pump moves events from in to out through an unbounded queue, so the read
// loop never blocks on a slow consumer: a `subscribe` backlog can be larger
// than any buffer, and the read loop must keep going to see the response.
func pump(in <-chan Event, out chan<- Event) {
	var q []Event
	for in != nil || len(q) > 0 {
		var send chan<- Event
		var next Event
		if len(q) > 0 {
			send, next = out, q[0]
		}
		select {
		case ev, ok := <-in:
			if !ok {
				in = nil
				continue
			}
			q = append(q, ev)
		case send <- next:
			q = q[1:]
		}
	}
	close(out)
}

func (c *Client) readLoop(in chan<- Event) {
	sc := bufio.NewScanner(c.conn)
	sc.Buffer(make([]byte, 1024*1024), 64*1024*1024)
	for sc.Scan() {
		var m message
		if json.Unmarshal(sc.Bytes(), &m) != nil {
			continue
		}
		if m.ID == nil && m.Method == "event" {
			var ev Event
			if json.Unmarshal(m.Params, &ev) == nil {
				in <- ev
			}
			continue
		}
		if m.ID != nil {
			c.mu.Lock()
			ch := c.pending[*m.ID]
			delete(c.pending, *m.ID)
			c.mu.Unlock()
			if ch != nil {
				ch <- m
			}
		}
	}
	close(in)
	c.mu.Lock()
	for id, ch := range c.pending {
		close(ch)
		delete(c.pending, id)
	}
	c.mu.Unlock()
}

// Events is the stream of event notifications.
func (c *Client) Events() <-chan Event { return c.events }

// Call sends a request and waits for its response, decoding the result into
// out (if non-nil).
func (c *Client) Call(method string, params any, out any) error {
	if params == nil {
		params = map[string]any{}
	}
	c.mu.Lock()
	c.nextID++
	id := c.nextID
	ch := make(chan message, 1)
	c.pending[id] = ch
	b, _ := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": id, "method": method, "params": params})
	_, err := c.conn.Write(append(b, '\n'))
	c.mu.Unlock()
	if err != nil {
		return err
	}
	m, ok := <-ch
	if !ok {
		return errors.New("connection closed")
	}
	if m.Error != nil {
		return m.Error
	}
	if out != nil {
		return json.Unmarshal(m.Result, out)
	}
	return nil
}

// Hello is the server's answer to `hello`.
type Hello struct {
	Protocol     string   `json:"protocol"`
	Version      int      `json:"version"`
	Server       string   `json:"server"`
	Capabilities []string `json:"capabilities"`
	Run          struct {
		RunID   string `json:"run-id"`
		Name    string `json:"name"`
		Workdir string `json:"workdir"`
	} `json:"run"`
}

// Hello performs the handshake.
func (c *Client) Hello(client string) (Hello, error) {
	var h Hello
	err := c.Call("hello", map[string]any{"version": ProtocolVersion, "client": client}, &h)
	return h, err
}

// Subscribe asks for the run's events after seq `since` (0 = all), then live.
func (c *Client) Subscribe(since int64) error {
	return c.Call("subscribe", map[string]any{"since": since}, nil)
}

// ReadResult is a page of a work-dir file.
type ReadResult struct {
	Data string `json:"data"`
	Next int64  `json:"next"`
	Size int64  `json:"size"`
	EOF  bool   `json:"eof"`
}

// Read pages a file in the run's work dir (offset < 0 counts from the end).
func (c *Client) Read(path string, offset int64, limit int) (ReadResult, error) {
	var r ReadResult
	err := c.Call("read", map[string]any{"path": path, "offset": offset, "limit": limit}, &r)
	return r, err
}

// Cancel cancels the run.
func (c *Client) Cancel() error { return c.Call("cancel", nil, nil) }

// Close closes the connection.
func (c *Client) Close() error { return c.conn.Close() }
