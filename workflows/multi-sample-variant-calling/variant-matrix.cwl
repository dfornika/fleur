#!/usr/bin/env cwl-runner
cwlVersion: v1.2
class: CommandLineTool
label: "variant-matrix — sample x site genotype table, optionally scored against a truth set"
doc: |
  Turns a multi-sample VCF into a tab-separated matrix (one row per site, one
  column per sample, `1` = carries the ALT allele, `0` = reference, `.` =
  no call). With `truth` (a TSV of `sample chrom pos ref alt ...`, as written
  by test-data/short-reads/generate_data.py) it also writes
  `concordance.tsv` with per-sample true/false positives and false negatives.

requirements:
  InitialWorkDirRequirement:
    listing:
      - entryname: variant_matrix.py
        entry: |
          import argparse, csv

          p = argparse.ArgumentParser()
          p.add_argument("vcf")
          p.add_argument("--truth")
          p.add_argument("--min-qual", type=float, default=0.0)
          a = p.parse_args()

          samples, sites = [], []
          with open(a.vcf) as fh:
              for line in fh:
                  if line.startswith("##"):
                      continue
                  f = line.rstrip("\n").split("\t")
                  if line.startswith("#CHROM"):
                      samples = f[9:]
                      continue
                  qual = float(f[5]) if f[5] != "." else 0.0
                  if qual < a.min_qual:
                      continue
                  alts = f[4].split(",")
                  fmt = f[8].split(":")
                  gi = fmt.index("GT")
                  calls = {}
                  for s, col in zip(samples, f[9:]):
                      gt = col.split(":")[gi].replace("|", "/")
                      if "." in gt:
                          calls[s] = None
                      else:
                          calls[s] = sorted({int(x) for x in gt.split("/")} - {0})
                  sites.append((f[0], int(f[1]), f[3], alts, qual, calls))

          with open("variant_matrix.tsv", "w") as out:
              out.write("\t".join(["chrom", "pos", "ref", "alt", "qual"] + samples) + "\n")
              for chrom, pos, ref, alts, qual, calls in sites:
                  cells = ["." if calls[s] is None else ("1" if calls[s] else "0") for s in samples]
                  out.write("\t".join([chrom, str(pos), ref, ",".join(alts), "%.1f" % qual] + cells) + "\n")

          called = set()
          for chrom, pos, ref, alts, qual, calls in sites:
              for s in samples:
                  for i in calls[s] or []:
                      called.add((s, chrom, pos, ref, alts[i - 1]))

          if a.truth:
              truth = set()
              with open(a.truth) as fh:
                  for row in csv.DictReader(fh, delimiter="\t"):
                      truth.add((row["sample"], row["chrom"], int(row["pos"]), row["ref"], row["alt"]))
              with open("concordance.tsv", "w") as out:
                  out.write("sample\ttrue_pos\tfalse_pos\tfalse_neg\n")
                  for s in samples:
                      c = {v for v in called if v[0] == s}
                      t = {v for v in truth if v[0] == s}
                      out.write("%s\t%d\t%d\t%d\n" % (s, len(c & t), len(c - t), len(t - c)))
          print("%d sites, %d samples" % (len(sites), len(samples)))

baseCommand: [python3, variant_matrix.py]

inputs:
  vcf:
    type: File
    label: "Multi-sample VCF (uncompressed)"
    inputBinding: {position: 1}
  truth:
    type: File?
    label: "Truth set (TSV: sample, chrom, pos, ref, alt)"
    inputBinding: {prefix: --truth}
  min_qual:
    type: float
    default: 20.0
    label: "Ignore sites with QUAL below this"
    inputBinding: {prefix: --min-qual}

stdout: matrix.log

outputs:
  matrix:
    type: File
    outputBinding: {glob: variant_matrix.tsv}
  concordance:
    type: File?
    outputBinding: {glob: concordance.tsv}
