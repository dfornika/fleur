#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: CommandLineTool
label: "qc-report — collate per-sample read statistics and apply pass/fail thresholds"
doc: |
  Reads the `*.stats.json` files from `fastq-stats` and writes a report
  (`qc_report.tsv` or `qc_report.json`). A sample passes when it has at least
  `min_reads` reads and a mean base quality of at least `min_mean_quality`.

  The tool writes `cwl.output.json` itself, so besides the report File it can
  return the list of passing sample ids as a plain `string[]` output.

requirements:
  InitialWorkDirRequirement:
    listing:
      - entryname: qc_report.py
        entry: |
          import argparse, json

          p = argparse.ArgumentParser()
          p.add_argument("stats", nargs="+")
          p.add_argument("--min-mean-quality", type=float, required=True)
          p.add_argument("--min-reads", type=int, required=True)
          p.add_argument("--format", choices=["tsv", "json"], default="tsv")
          p.add_argument("--title", default="Read QC")
          a = p.parse_args()

          rows = []
          for path in a.stats:
              with open(path) as fh:
                  s = json.load(fh)
              reasons = []
              if s["reads"] < a.min_reads:
                  reasons.append("reads<{}".format(a.min_reads))
              if s["mean_quality"] < a.min_mean_quality:
                  reasons.append("meanQ<{}".format(a.min_mean_quality))
              s["status"] = "FAIL" if reasons else "PASS"
              s["reasons"] = ";".join(reasons) or "-"
              rows.append(s)
          rows.sort(key=lambda s: s["id"])

          cols = ["id", "layout", "reads", "bases", "mean_quality", "pct_q30",
                  "pct_gc", "status", "reasons"]
          name = "qc_report." + a.format
          with open(name, "w") as fh:
              if a.format == "tsv":
                  fh.write("# {}\n".format(a.title))
                  fh.write("\t".join(cols) + "\n")
                  for s in rows:
                      fh.write("\t".join(str(s[c]) for c in cols) + "\n")
              else:
                  json.dump({"title": a.title,
                             "thresholds": {"min_reads": a.min_reads,
                                            "min_mean_quality": a.min_mean_quality},
                             "samples": [{c: s[c] for c in cols} for s in rows]},
                            fh, indent=2)

          passed = [s["id"] for s in rows if s["status"] == "PASS"]
          with open("cwl.output.json", "w") as fh:
              json.dump({"report": {"class": "File", "location": name},
                         "passed_samples": passed}, fh)
          print("{}/{} samples passed QC".format(len(passed), len(rows)))

baseCommand: [python3, qc_report.py]

inputs:
  stats:
    type: File[]
    label: "Per-sample statistics from fastq-stats"
    inputBinding: {position: 1}
  min_mean_quality:
    type: float
    inputBinding: {prefix: --min-mean-quality}
  min_reads:
    type: int
    inputBinding: {prefix: --min-reads}
  report_format:
    type:
      type: enum
      symbols: [tsv, json]
    default: tsv
    inputBinding: {prefix: --format}
  title:
    type: string?
    inputBinding: {prefix: --title}

stdout: report.log

outputs:
  report:
    type: File
    label: "QC report (TSV or JSON)"
  passed_samples:
    type: string[]
    label: "Ids of the samples that passed QC"
