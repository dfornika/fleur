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
    curl -fL https://github.com/fleur-cwl/fleur/releases/latest/download/fleur-linux-amd64.tar.gz |
      tar -xz -C ~/.local/share/fleur --strip-components=1
    ln -sf ~/.local/share/fleur/bin/* ~/.local/bin/
    ```

=== "ARM (aarch64)"

    ```bash
    mkdir -p ~/.local/share/fleur ~/.local/bin
    curl -fL https://github.com/fleur-cwl/fleur/releases/latest/download/fleur-linux-arm64.tar.gz |
      tar -xz -C ~/.local/share/fleur --strip-components=1
    ln -sf ~/.local/share/fleur/bin/* ~/.local/bin/
    ```

This installs the `fleur` command. Check it:

```bash
fleur version
```

??? note "If you see `command not found`"

    `~/.local/bin` isn't on your `PATH`. Add this line to `~/.bashrc` and open
    a new terminal:

    ```bash
    export PATH="$HOME/.local/bin:$PATH"
    ```

??? note "If it shows another version, or says the jar is too old"

    The `FLEUR_JAR` environment variable selects another jar. Run
    `unset FLEUR_JAR`, and remove the line that sets it, for example from
    `~/.bashrc`.

??? note "The other commands"

    Two more commands come with it. `cwl-runner` does the same as `fleur run`,
    under the name that other CWL tools expect. If `cwltool` is installed too,
    it also provides a `cwl-runner`; `which cwl-runner` shows which one you get.
    `fleur-tui` is the program behind `fleur watch`.

To update, run the download commands again. To remove Fleur, delete
`~/.local/share/fleur` and the `fleur`,
`fleur-tui` and `cwl-runner` links in `~/.local/bin`.

### For everyone on a cluster

Unpack the archive into a shared directory instead of `~/.local/share/fleur`,
and put its `bin` directory on people's `PATH`, for example with a module file.
It can be read-only.

### Older versions

The [releases page](https://github.com/fleur-cwl/fleur/releases) has every
version, with checksums in `SHA256SUMS`.

## Check that it works

The demo pipeline needs only `python3`. It does no real work, so it's a safe
way to see a run:

```bash
fleur run ~/.local/share/fleur/workflows/demo/demo.cwl --n 8 --min-secs 1 --max-secs 5
```

Add `--watch` after `run` to see it in the [terminal view](tui.md) instead, or
open that afterwards, from the same directory:

```bash
fleur watch
```

Next: [write your first workflow](tutorial.md).

## Build from source

You also need the [Clojure CLI](https://clojure.org/guides/install_clojure),
and [Go](https://go.dev/dl/) 1.27 or newer for the terminal view.

```bash
git clone https://github.com/fleur-cwl/fleur.git
cd fleur
scripts/install.sh
```

This builds Fleur and links `fleur`, `cwl-runner` and `fleur-tui` into
`~/.local/bin`, or into another directory: `scripts/install.sh DIR`. The links
point into the clone, so keep it.

To update, run `git pull` and `scripts/install.sh` again.
