# The run control protocol

A running Fleur run can be watched and steered from another process, such
as the cockpit TUI, a script or an editor. The client connects to the run's
**control socket** and speaks **JSON-RPC 2.0**, one JSON object per line.
The protocol is language-neutral: the schemas below are the whole contract.

- Schemas: `fleur.protocol` (Malli) is the source of truth;
  [`protocol.schema.json`](protocol.schema.json) is the same as JSON Schema,
  regenerated with `(fleur.protocol/write-json-schema!)` (a test fails if
  it drifts).
- Server: `fleur.server`. Protocol version: **1**.

## Finding a run's socket

Every running run with a control socket writes
`<workdir>/.fleur/runs/<run-id>/control.json`:

```json
{"socket": "/…/work/.fleur/runs/<run-id>/control.sock", "protocol": 1, "pid": 12345}
```

The socket sits beside it, unless that path is too long for a Unix socket
address (about 100 bytes); then it is `$TMPDIR/fleur-<id>.sock`. Read
`control.json` rather than guessing. Both files are removed when the run
ends, so a `control.json` means the run is live (or was killed with
`kill -9`: a connection attempt then fails).

The CLI opens the socket by default (`--no-control-socket` turns it off),
and so does `fleur.api/run!`. Plain library calls (`fleur.process/run`) pass
`:fleur.engine/control-socket? true` to get one.

## Messages

Requests (client → server):

```json
{"jsonrpc": "2.0", "id": 1, "method": "hello", "params": {"version": 1, "client": "fleur-tui 0.1"}}
```

Responses carry the request's `id` and either a `result` or an `error`:

```json
{"jsonrpc": "2.0", "id": 1, "result": {"protocol": "fleur", "version": 1, …}}
{"jsonrpc": "2.0", "id": 2, "error": {"code": -32602, "message": "invalid params for read", "data": {"path": ["should be a string"]}}}
```

Requests on one connection are answered in order. Run events are pushed to
subscribed clients as notifications (no `id`):

```json
{"jsonrpc": "2.0", "method": "event", "params": {"seq": 17, "t": 1796499764101, "event": "task-start", "data": {…}}}
```

## Methods

| method | params | result |
|---|---|---|
| `hello` | `version` (newest the client speaks), `client`? | `protocol` ("fleur"), `version`, `server`, `capabilities`, `run` {`run-id`, `name`, `workdir`} |
| `snapshot` | | `seq`, `state`: the run state (as in `fleur.events`) after event `seq` |
| `subscribe` | `since`? | `seq`. Events after `since` are sent first (`0` = the whole run; absent = only new ones), then live events, with no gap or duplicate |
| `unsubscribe` | | `{}` |
| `nav` | `path`, `depth`? (default 1) | `path`, `value`: one node of the navigable run state |
| `read` | `path`, `offset`? (negative = from the end), `limit`? (default 64 KiB) | `path`, `offset`, `next`, `size`, `eof`, `data` (UTF-8 text) |
| `cancel` | | `cancelled`: the run stops starting work and kills its tasks; it ends `cancelled` |

Send `hello` first. A client that wants a live view calls `subscribe` with
`since: 0` and folds the events into its own state, or calls `snapshot`
and then `subscribe` with `since` set to the snapshot's `seq`. Event
notifications may arrive before the `subscribe` response; the response's
`seq` is the last event sent before the subscription went live.

### Events

`event` is one of the `fleur.events` lifecycle events, among them
`run-start`, `workflow-start`/`-done`, `step-start`/`-done`/`-skipped`,
`scatter-start`/`-progress`/`-done`, `task-start`, `task-submitted`,
`task-running` (the local executor started it, after waiting for free
cores/RAM), `task-state` (SLURM queue state), `task-done` (exit code, `usage`),
`task-outputs`, `task-cached`, `task-retry`, `tool-failed`,
`image-pull`/`-ready`, `*-warning`, `run-outputs` and `run-summary` (the
last). They are the same events, in the same order, as the run's
`events.jsonl`. New event types and fields can appear in later versions
without a version bump, so clients should ignore what they don't know.

### Navigation

`nav` walks the same navigable state as `fleur.api` in the REPL. A path
is a list of map keys (strings) and vector indices (integers):

```
[]                                          the run state
["steps"]                                   steps by path
["steps", "align"]                          a step, with its tasks and sub-steps
["tasks", "/w/ab/cd…", "files"]             a task's work-dir files
["tasks", "/w/ab/cd…", "files", "command.err"]   that file's contents (capped)
["tasks", "/w/ab/cd…", "inputs", 0]         the task that produced input 0
["tasks", "/w/ab/cd…", "source"]            where it is defined in the CWL files
["run", "outputs", "report"]                the task that made this output
["run", "resumed-from"]                     the run this one resumed
```

[Runs from the REPL](repl.md#the-state-and-navigating-it) lists every link.
Data files (JSON, EDN, YAML, CWL, CSV, TSV) come back as data; use `read` for
their text.

Collections deeper than `depth` come back as `{"$coll": "map"|"vector",
"count": n}`, so a client can load a big subtree one level at a time.

### Reading files

`read` pages or tails a file inside the run's work dir (other paths are
refused). Use it to tail a task's stderr: start with `offset: -4096`, then
poll with `offset` set to the last `next`.

## Errors

| code | meaning |
|---|---|
| -32700 | parse error (not JSON) |
| -32600 | invalid request (not a JSON-RPC request) |
| -32601 | unknown method |
| -32602 | invalid params (`data` says which, readably) |
| -32603 | internal error |
| -32001 | not found (a `nav` path or `read` file) |
| -32002 | unsupported protocol version |

## Slow clients

Each connection has a bounded outgoing queue. A client that stops reading
long enough to fill it is disconnected rather than slowing the run down. It
can reconnect and `subscribe` with `since` set to the last `seq` it saw.

## Trying it by hand

```bash
sock=$(jq -r .socket work/.fleur/runs/*/control.json | head -1)
printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"hello","params":{"version":1}}' \
              '{"jsonrpc":"2.0","id":2,"method":"subscribe","params":{"since":0}}' \
  | socat - UNIX-CONNECT:"$sock"
```
