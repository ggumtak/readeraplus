"""Summarize the raw repeat data. Each fork has 24 measured turns per condition."""
import csv
import math
from collections import defaultdict
from pathlib import Path
from statistics import median

root = Path(__file__).resolve().parents[3] / "docs/shelf-sync/performance"

def read(build):
    data = defaultdict(lambda: defaultdict(list))
    with (root / (build + ".tsv")).open() as stream:
        for run, name, value in csv.reader(stream, delimiter="\t"):
            data[name][run].append(float(value))
    for key, runs in data.items():
        assert len(runs) == 3, key
        if key.endswith(".turn"):
            assert all(len(values) == 24 for values in runs.values())
    return data

def summary(data, key, mode):
    runs = data[key].values()
    if mode == "first":
        values = [r[0] for r in runs]
    elif mode == "warm":
        values = [median(r[1:]) for r in runs]
    elif mode == "p95":
        values = [sorted(r)[math.ceil(len(r)*.95)-1] for r in runs]
    else:
        values = [median(r) for r in runs]
    return " / ".join(f"{v:.2f}" for v in values) + f" | {median(values):.2f}"

data = [read(k) for k in ("baseline", "candidate")]
print("| 항목 | 기준 A / B / C | 중앙값 | 후보 A / B / C | 중앙값 |")
print("|---|---:|---:|---:|---:|")
for key in data[0]:
    if key.endswith(".readMiB") and not key.startswith(("manual", "cloud")):
        continue
    if key.startswith(("manual", "cloud", "recent")):
        modes = ("first", "warm")
    elif key.endswith(".turn"):
        modes = ("p50", "p95")
    else:
        modes = ("",)
    for mode in modes:
        print(f"| {key} {mode} | " + " | ".join(summary(d, key, mode) for d in data) + " |")
