# Your first workflow

In this tutorial you write a small workflow, run it, change an input, and
rerun only what changed. It needs no containers. You should have
[installed Fleur](install.md) first.

The workflow counts the words in some text files, then ranks the files by
length.

```bash
mkdir words && cd words
echo "the quick brown fox" > fox.txt
echo "to be or not to be" > hamlet.txt
echo "call me ishmael" > whale.txt
```

## Describe a tool

In CWL, each command is described in its own file: what it takes, what it
produces, and how to build the command line. Save this as `count-words.cwl`:

```yaml title="count-words.cwl"
cwlVersion: v1.2
class: CommandLineTool
baseCommand: [wc, -w]
inputs:
  text:
    type: File
    inputBinding: {position: 1}
outputs:
  count:
    type: stdout
stdout: $(inputs.text.nameroot).count
```

`inputBinding` puts the file on the command line. The output is whatever the
command prints, saved as `fox.count` for an input called `fox.txt`.

A tool runs on its own, which is handy for testing. Its input `text` is a
flag:

```bash
cwl-runner count-words.cwl --text fox.txt
```

The result is a JSON description of the outputs. In a terminal it goes to
`outputs.json`; if you pipe or redirect the command, it goes to standard
output.

## Connect tools into a workflow

A second tool sorts the counts, largest first:

```yaml title="rank.cwl"
cwlVersion: v1.2
class: CommandLineTool
baseCommand: [sort, -n, -r]
inputs:
  counts:
    type: File[]
    inputBinding: {position: 1}
outputs:
  report:
    type: stdout
stdout: report.txt
```

The workflow connects them:

```yaml title="words.cwl"
cwlVersion: v1.2
class: Workflow
requirements:
  ScatterFeatureRequirement: {}

inputs:
  texts:
    type: File[]
    doc: Text files to count

outputs:
  report:
    type: File
    outputSource: rank/report

steps:
  count:
    run: count-words.cwl
    scatter: text          # one task per file
    in: {text: texts}
    out: [count]
  rank:
    run: rank.cwl
    in: {counts: count/count}
    out: [report]
```

You never say what order to run things in. `rank` uses `count`'s output, so it
waits for it; the `count` tasks don't depend on each other, so they run in
parallel.

Ask Fleur what the workflow takes:

```console
$ cwl-runner words.cwl --help
Inputs of words.cwl: words.cwl

Usage: cwl-runner [options] words.cwl [job.yml] [input flags]

  --texts FILE...                   File[]  (required)
        Text files to count
        several values, repeated flags, or a quoted glob ('dir/*.ext')
```

## Run it

```bash
cwl-runner --outdir results words.cwl --texts fox.txt hamlet.txt whale.txt
```

`--outdir` puts the final outputs somewhere easy to find:

```console
$ cat results/report.txt
6 /home/ada/words/hamlet.txt
4 /home/ada/words/fox.txt
3 /home/ada/words/whale.txt
```

Everything else is in `work/`, with one directory per task. See
[Work directory](workdir.md) for what's in there.

## Change something and resume

Make one file longer, then run the same command with `--resume`:

```bash
echo "one two three four five six seven" > fox.txt
cwl-runner --resume --outdir results words.cwl --texts fox.txt hamlet.txt whale.txt
```

```text
[fleur] run voluminous_almeida … resuming special_jang
[fleur] ▶ count (CommandLineTool)
[fleur] ↺ count/2 (cached)
[fleur] ↺ count/1 (cached)
[fleur] ✓ count · 3 tasks (255ms)
[fleur] ▶ rank (CommandLineTool)
[fleur] ✓ rank (120ms)
[fleur] run voluminous_almeida succeeded · 2 tasks executed, 2 cached (491ms)
```

Only `fox.txt` was counted again, and the ranking redone. (These are the plain
log lines, from `--no-progress`; in a terminal you see a live view.) Every run
gets a name, such as `special_jang`, that you can use to refer to it later.

## Where to go next

- [Giving a workflow its inputs](inputs.md): samplesheets, file patterns and
  job files.
- [Example pipelines](examples.md): complete workflows to run and copy from.
- [Containers](containers.md): run tools from Docker images.
- The [CWL user guide](https://www.commonwl.org/user_guide/): the language
  itself, in depth.
