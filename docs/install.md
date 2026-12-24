# Install

Fleur doesn't have packaged releases yet, so you build it from source. That
takes about a minute.

## What you need

| | for |
|---|---|
| Linux, with `bash` | running anything |
| [Java](https://adoptium.net/) 21 or newer | running Fleur |
| [Clojure CLI](https://clojure.org/guides/install_clojure) | building Fleur |
| Docker or [Apptainer](https://apptainer.org/) | workflows whose tools run in containers |
| [Go](https://go.dev/dl/) 1.27 or newer | building the terminal view (optional) |

## Build the runner

```bash
git clone https://github.com/dfornika/fleur.git
cd fleur
clojure -T:build uber
```

Then put `cwl-runner` on your `PATH`. A link is enough, and picks up later
builds:

```bash
mkdir -p ~/.local/bin
ln -s "$(pwd)/bin/cwl-runner" ~/.local/bin/cwl-runner
cwl-runner --version
```

??? note "If you see `command not found`"

    `~/.local/bin` isn't on your `PATH`. Add this line to `~/.bashrc` and open
    a new terminal:

    ```bash
    export PATH="$HOME/.local/bin:$PATH"
    ```

    If another CWL runner is installed, `which cwl-runner` shows which one you
    get: `cwltool` also provides a command with this name.

You can also copy just the jar from `target/` to another machine. Point
`FLEUR_JAR` at it, or run `java -jar cwl-runner-0.1.0-standalone.jar`.

## Build the terminal view

[`fleur-tui`](tui.md) follows runs live and looks through finished ones. It is
a separate program:

```bash
cd tui
go build -o ~/.local/bin/fleur-tui .
```

## Check that it works

The demo pipeline needs only `python3`. It does no real work, so it's a safe
way to see a run:

```bash
cwl-runner workflows/demo/demo.cwl --n 8 --min-secs 1 --max-secs 5
```

Run it from the top of the repository. While it runs, open the terminal view
from the same directory in a second terminal:

```bash
fleur-tui
```

Next: [write your first workflow](tutorial.md).

## Update

```bash
git pull
clojure -T:build uber
(cd tui && go build -o ~/.local/bin/fleur-tui .)
```
