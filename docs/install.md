# Install

Download a release, or [build from source](#build-from-source) to get changes
that aren't released yet.

## What you need

- Linux.
- [Java](https://adoptium.net/) 21 or newer. On a cluster, `module avail java`
  may list one.
- Docker or [Apptainer](https://apptainer.org/), for workflows whose tools run
  in containers.

## Download

=== "x86-64"

    ```bash
    mkdir -p ~/.local/share/fleur ~/.local/bin
    curl -fL https://github.com/dfornika/fleur/releases/latest/download/fleur-linux-amd64.tar.gz |
      tar -xz -C ~/.local/share/fleur --strip-components=1
    ln -sf ~/.local/share/fleur/bin/* ~/.local/bin/
    ```

=== "ARM (aarch64)"

    ```bash
    mkdir -p ~/.local/share/fleur ~/.local/bin
    curl -fL https://github.com/dfornika/fleur/releases/latest/download/fleur-linux-arm64.tar.gz |
      tar -xz -C ~/.local/share/fleur --strip-components=1
    ln -sf ~/.local/share/fleur/bin/* ~/.local/bin/
    ```

This installs two commands: `cwl-runner`, which runs workflows, and
[`fleur-tui`](tui.md), which shows runs in your terminal. Check them:

```bash
cwl-runner --version
fleur-tui -version
```

??? note "If you see `command not found`"

    `~/.local/bin` isn't on your `PATH`. Add this line to `~/.bashrc` and open
    a new terminal:

    ```bash
    export PATH="$HOME/.local/bin:$PATH"
    ```

    If another CWL runner is installed, `which cwl-runner` shows which one you
    get: `cwltool` also provides a command with this name.

To update, run the download commands again. To remove Fleur, delete
`~/.local/share/fleur` and the two links in `~/.local/bin`.

### For everyone on a cluster

Unpack the archive into a shared directory instead of `~/.local/share/fleur`,
and put its `bin` directory on people's `PATH`, for example with a module file.
It can be read-only.

### Older versions

The [releases page](https://github.com/dfornika/fleur/releases) has every
version, with checksums in `SHA256SUMS`.

## Check that it works

The demo pipeline needs only `python3`. It does no real work, so it's a safe
way to see a run:

```bash
cwl-runner ~/.local/share/fleur/workflows/demo/demo.cwl --n 8 --min-secs 1 --max-secs 5
```

While it runs, open the terminal view from the same directory in a second
terminal:

```bash
fleur-tui
```

Next: [write your first workflow](tutorial.md).

## Build from source

You also need the [Clojure CLI](https://clojure.org/guides/install_clojure),
and [Go](https://go.dev/dl/) 1.27 or newer for the terminal view.

```bash
git clone https://github.com/dfornika/fleur.git
cd fleur
clojure -T:build uber
(cd tui && go build -o ../target/fleur-tui .)
mkdir -p ~/.local/bin
ln -sf "$(pwd)/bin/cwl-runner" "$(pwd)/target/fleur-tui" ~/.local/bin/
```

To update, run `git pull` and the two build commands again.
