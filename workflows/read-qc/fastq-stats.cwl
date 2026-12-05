#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: CommandLineTool
label: "fastq-stats — read count, length, base quality and GC content for one sample"
doc: |
  Reads a sample's FASTQ file(s) (plain or gzipped) and writes summary
  statistics as JSON (`<id>.stats.json`). The sample is a record
  `{id, r1, r2?}`; its fields are bound to the command line by their own
  `inputBinding`s, so a single-end sample (no `r2`) adds no `--r2` flag.

  Runs on the host with `python3` (standard library only). The script ships
  with the tool through InitialWorkDirRequirement.

requirements:
  InitialWorkDirRequirement:
    listing:
      - entryname: fastq_stats.py
        entry: |
          import argparse, gzip, json

          def opener(path):
              with open(path, "rb") as fh:
                  magic = fh.read(2)
              return gzip.open(path, "rt") if magic == b"\x1f\x8b" else open(path)

          def stats(path, phred_offset):
              reads = bases = gc = qsum = q30 = 0
              min_len, max_len = None, 0
              with opener(path) as fh:
                  while True:
                      header = fh.readline()
                      if not header:
                          break
                      seq = fh.readline().strip()
                      fh.readline()
                      qual = fh.readline().strip()
                      n = len(seq)
                      reads += 1
                      bases += n
                      gc += seq.count("G") + seq.count("C")
                      for c in qual:
                          q = ord(c) - phred_offset
                          qsum += q
                          if q >= 30:
                              q30 += 1
                      min_len = n if min_len is None else min(min_len, n)
                      max_len = max(max_len, n)
              return {
                  "file": path.rsplit("/", 1)[-1],
                  "reads": reads,
                  "bases": bases,
                  "min_length": min_len or 0,
                  "max_length": max_len,
                  "mean_length": round(bases / reads, 2) if reads else 0,
                  "mean_quality": round(qsum / bases, 2) if bases else 0,
                  "pct_q30": round(100.0 * q30 / bases, 2) if bases else 0,
                  "pct_gc": round(100.0 * gc / bases, 2) if bases else 0,
              }

          p = argparse.ArgumentParser()
          p.add_argument("--id", required=True)
          p.add_argument("--r1", required=True)
          p.add_argument("--r2")
          p.add_argument("--phred-offset", type=int, default=33)
          a = p.parse_args()
          files = [stats(a.r1, a.phred_offset)]
          if a.r2:
              files.append(stats(a.r2, a.phred_offset))
          reads = sum(f["reads"] for f in files)
          bases = sum(f["bases"] for f in files)
          out = {
              "id": a.id,
              "layout": "paired" if a.r2 else "single",
              "reads": reads,
              "bases": bases,
              "mean_quality": round(sum(f["mean_quality"] * f["bases"] for f in files) / bases, 2) if bases else 0,
              "pct_q30": round(sum(f["pct_q30"] * f["bases"] for f in files) / bases, 2) if bases else 0,
              "pct_gc": round(sum(f["pct_gc"] * f["bases"] for f in files) / bases, 2) if bases else 0,
              "files": files,
          }
          with open(a.id + ".stats.json", "w") as fh:
              json.dump(out, fh, indent=2)
          print("{}: {} reads, mean Q {:.1f}".format(a.id, reads, out["mean_quality"]))

baseCommand: [python3, fastq_stats.py]

inputs:
  sample:
    label: "One sample: id, mate-1 FASTQ, optional mate-2 FASTQ"
    type:
      type: record
      name: Sample
      fields:
        id:
          type: string
          inputBinding: {prefix: --id}
        r1:
          type: File
          inputBinding: {prefix: --r1}
        r2:
          type: File?
          inputBinding: {prefix: --r2}
    inputBinding: {position: 1}
  phred_offset:
    type: int
    default: 33
    label: "Quality score offset (33 for modern Illumina)"
    inputBinding: {prefix: --phred-offset, position: 2}

stdout: stats.log

outputs:
  stats:
    type: File
    label: "Per-sample statistics (JSON)"
    outputBinding:
      glob: "*.stats.json"
