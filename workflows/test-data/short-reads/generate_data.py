#!/usr/bin/env python3
"""Generate a small, deterministic short-read dataset with known variants.

Writes, next to this script:

  reference.fasta            one 10 kb contig ("chr1"), random sequence
  fastq/<id>_R1.fastq.gz     reads (and _R2 for paired samples)
  truth.tsv                  the SNPs planted in each sample (1-based positions)
  samplesheet.csv            id,r1,r2 (r2 empty for single-end samples)
  samplesheet-full.csv       the same plus per-sample metadata columns

Samples:

  sampleA  paired-end, 30x, good quality, 2 shared + 3 private SNPs
  sampleB  paired-end, 30x, good quality, 2 shared + 2 private SNPs
  sampleC  paired-end, 30x, quality decays along the read (fails read QC);
           2 shared + 2 private SNPs
  sampleD  single-end, 30x, good quality, 2 shared + 1 private SNP

Every sample is homozygous for its SNPs (a haploid-like genome), so bcftools
calls them as 1/1. Output is byte-for-byte reproducible (fixed seed, gzip
mtime 0).
"""
import gzip
import os
import random

HERE = os.path.dirname(os.path.abspath(__file__))
SEED = 20261205
GENOME_LEN = 10_000
READ_LEN = 100
FRAG_MEAN, FRAG_SD = 300, 30
COVERAGE = 30
CONTIG = "chr1"

SHARED_SNPS = [1500, 7200]
SAMPLES = [
    # id, paired?, private SNP positions, quality profile, group
    ("sampleA", True, [820, 3333, 9100], "good", "control"),
    ("sampleB", True, [2048, 5555], "good", "control"),
    ("sampleC", True, [4200, 8080], "decay", "treated"),
    ("sampleD", False, [6400], "good", "treated"),
]

COMP = str.maketrans("ACGT", "TGCA")


def revcomp(s):
    return s.translate(COMP)[::-1]


def make_reference(rng):
    return "".join(rng.choice("ACGT") for _ in range(GENOME_LEN))


def mutate(ref, positions, rng):
    """Apply SNPs at 1-based positions; returns (genome, [(pos, ref, alt)])."""
    g = list(ref)
    snps = []
    for pos in sorted(positions):
        r = g[pos - 1]
        alt = rng.choice([b for b in "ACGT" if b != r])
        g[pos - 1] = alt
        snps.append((pos, r, alt))
    return "".join(g), snps


def qualities(profile, rng):
    if profile == "good":
        return [max(25, min(41, int(rng.gauss(37, 2)))) for _ in range(READ_LEN)]
    # "decay": starts fine, falls to ~Q8 by the end of the read
    out = []
    for i in range(READ_LEN):
        mean = 36 - 28 * (i / (READ_LEN - 1)) ** 1.5
        out.append(max(2, min(41, int(rng.gauss(mean, 3)))))
    return out


def add_errors(seq, quals, rng):
    s = list(seq)
    for i, q in enumerate(quals):
        if rng.random() < 10 ** (-q / 10):
            s[i] = rng.choice([b for b in "ACGT" if b != s[i]])
    return "".join(s)


def fastq_record(name, seq, quals):
    return "@{}\n{}\n+\n{}\n".format(
        name, seq, "".join(chr(q + 33) for q in quals))


def open_gz(path):
    # mtime=0 and no filename in the header -> reproducible bytes
    raw = open(path, "wb")
    return raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0)


def simulate(sample_id, genome, paired, profile, rng, outdir):
    n_frags = GENOME_LEN * COVERAGE // (2 * READ_LEN if paired else READ_LEN)
    paths = [os.path.join(outdir, sample_id + "_R1.fastq.gz")]
    if paired:
        paths.append(os.path.join(outdir, sample_id + "_R2.fastq.gz"))
    handles = [open_gz(p) for p in paths]
    for k in range(n_frags):
        frag = max(READ_LEN, int(rng.gauss(FRAG_MEAN, FRAG_SD)))
        start = rng.randrange(0, GENOME_LEN - frag + 1)
        fragment = genome[start:start + frag]
        if rng.random() < 0.5:
            fragment = revcomp(fragment)
        name = "{}:{}".format(sample_id, k + 1)
        q1 = qualities(profile, rng)
        r1 = add_errors(fragment[:READ_LEN], q1, rng)
        handles[0][1].write(fastq_record(name + "/1", r1, q1).encode())
        if paired:
            q2 = qualities(profile, rng)
            r2 = add_errors(revcomp(fragment)[:READ_LEN], q2, rng)
            handles[1][1].write(fastq_record(name + "/2", r2, q2).encode())
    for raw, gz in handles:
        gz.close()
        raw.close()
    return paths


def main():
    rng = random.Random(SEED)
    ref = make_reference(rng)
    with open(os.path.join(HERE, "reference.fasta"), "w") as fh:
        fh.write(">{} synthetic reference\n".format(CONTIG))
        for i in range(0, len(ref), 70):
            fh.write(ref[i:i + 70] + "\n")

    fq_dir = os.path.join(HERE, "fastq")
    os.makedirs(fq_dir, exist_ok=True)
    truth, sheet, full = [], [], []
    for sid, paired, private, profile, group in SAMPLES:
        genome, snps = mutate(ref, SHARED_SNPS + private, rng)
        paths = simulate(sid, genome, paired, profile, rng, fq_dir)
        rel = [os.path.relpath(p, HERE) for p in paths]
        r2 = rel[1] if paired else ""
        sheet.append((sid, rel[0], r2))
        full.append((sid, rel[0], r2, group, "true" if paired else "false"))
        for pos, r, a in snps:
            truth.append((sid, CONTIG, pos, r, a,
                          "shared" if pos in SHARED_SNPS else "private"))

    with open(os.path.join(HERE, "truth.tsv"), "w") as fh:
        fh.write("sample\tchrom\tpos\tref\talt\tkind\n")
        for row in truth:
            fh.write("\t".join(str(x) for x in row) + "\n")
    with open(os.path.join(HERE, "samplesheet.csv"), "w") as fh:
        fh.write("id,r1,r2\n")
        for row in sheet:
            fh.write(",".join(row) + "\n")
    with open(os.path.join(HERE, "samplesheet-full.csv"), "w") as fh:
        fh.write("id,r1,r2,group,paired\n")
        for row in full:
            fh.write(",".join(row) + "\n")


if __name__ == "__main__":
    main()
