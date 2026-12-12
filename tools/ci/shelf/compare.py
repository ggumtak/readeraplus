"""Summarize crossed JVM runs. No outlier removal or rounding before aggregation."""
from collections import defaultdict
from statistics import median
from math import ceil
from pathlib import Path
import sys

path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3] / "docs/shelf-sync/cross/raw.tsv"
runs = defaultdict(lambda: defaultdict(list))
orders = []
for line in path.read_text().splitlines():
    r, order, code, busy, metric, value = line.split()
    key = (int(r), code)
    if key not in runs:
        orders.append(key)
    assert busy == ("true" if int(r) % 2 == 0 else "false")
    runs[key][metric].append(float(value))
schedule = ["RPN", "NPR", "PNR", "RNP", "NRP", "PRN"]
assert orders == [(r, code) for r, order in enumerate(schedule, 1) for code in order]
summary = defaultdict(lambda: defaultdict(list))
for (r, code), metrics in runs.items():
    assert metrics["scroll.last"][0] >= 100
    assert metrics["pdf.renders"][0] >= 68
    for name, series in metrics.items():
        if name.endswith(".turn") or name == "scroll":
            assert len(series) == (128 if name == "scroll" else 32)
            if name == "scroll":
                summary["scroll.first"][code].append(series[0])
                series = series[1:]
            summary[name + ".p50"][code].append(median(series))
            summary[name + ".p95"][code].append(sorted(series)[ceil(len(series)*.95)-1])
        elif len(series) == 3:
            summary[name + ".first"][code].append(series[0])
            summary[name + ".warm"][code].append(median(series[1:]))
        else:
            assert len(series) == 1
            summary[name][code].append(series[0])

print("| 항목 | 221 | 906485c | 후보 | 후보 − 기준 | 6회 중 후보가 낮은 횟수 |")
print("|---|---:|---:|---:|---:|---:|")
for name, values in summary.items():
    b = "P" if name.startswith(("manual", "cloud")) else "R"
    assert len(values[b]) == len(values["N"]) == 6
    if name.endswith("readMiB.first") or name.endswith("readMiB.warm") or ".readMiB" not in name:
        row = [f"{median(values[k]):.2f}" if values[k] else "—" for k in "RPN"]
        diff = median(values["N"]) - median(values[b])
        lower = sum(x < y for x,y in zip(values["N"], values[b]))
        print("|", " | ".join([name] + row + [f"{diff:+.2f}", str(lower)]), "|")

print("\n### 여섯 회차 중 가장 큰 메모리 관측값 (MiB)\n")
print("| 항목 | 221 | 906485c | 후보 |")
print("|---|---:|---:|---:|")
for name, values in summary.items():
    if name.endswith(("rssMiB", "heapMiB", "hwmMiB")):
        print("|", " | ".join([name] + [f"{max(values[k]):.2f}" for k in "RPN"]), "|")

print("\n### 주요 지표의 회차별 결과\n")
print("| 항목 | 버전 | 1 | 2 | 3 | 4 | 5 | 6 |")
print("|---|---|---:|---:|---:|---:|---:|---:|")
for name in ("manual.first", "scroll.p50", "pdf.open", "epub.busy.turn.p95", "pdf.busy.turn.p95",
             "epub.busy.rssMiB", "pdf.busy.rssMiB", "read.hwmMiB"):
    for code in "RPN":
        series = summary[name][code]
        if series:
            print("|", " | ".join([name, code] + [f"{v:.2f}" for v in series]), "|")
