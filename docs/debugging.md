# When a task fails

Fleur stops the run at the first task that fails and tells you where to look:

```text
cwl-runner error: python3 failed (exit 1)
  work dir: /home/ada/project/work/ab/dfe34863408185d8c9b4781b085482
  stderr (last lines):
    no reads in input
```

## Look at the task

Often those last lines are enough. If not, everything about the task is in its
work directory:

```bash
cd /home/ada/project/work/ab/dfe34863408185d8c9b4781b085482
cat .command.sh      # the command that ran
cat .command.err     # everything it printed to standard error
ls out               # what it had written
```

[Work directory](workdir.md) lists the other files. In the
[terminal view](tui.md) the failed task is already selected, with its standard
error open.

## Run it again by hand

`.command.run` is a complete script, with the environment and the container, so
you can try the task on its own:

```bash
bash .command.run; cat .exitcode
```

## Fix it and carry on

Correct the tool, the input or the configuration, then:

```bash
cwl-runner --rerun last
```

Only the failed task and what comes after it need to run, along with anything
your fix changed. See [Resume and rerun](resume.md).

## Failures that aren't a bug

Some tasks fail because they ran out of memory or time, or a cluster node went
down. Fleur can retry those by itself, with more memory or time each attempt:

```yaml title="fleur.yml"
retry:
  maxRetries: 2
  maxMemory: 256G
```

You can also retry on particular exit codes. See
[the `retry` settings](config.md#retry-retries-and-resource-escalation).

## When nothing ran at all

Fleur checks a run before starting it, and reports every problem it finds at
once:

```console
$ cwl-runner words.cwl --textz x
cwl-runner: unknown input --textz (did you mean --texts?)
(see: cwl-runner words.cwl --help)
```

- `cwl-runner workflow.cwl --help` lists the inputs and their types.
- `cwl-runner --show-config` prints the configuration in effect.

## More detail

`-v` prints each command as it runs. `--log-file run.edn` writes a full record
of the run to a file, whatever is on screen.
