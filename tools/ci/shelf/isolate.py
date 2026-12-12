"""Summarize one balanced block. Each row in the input is an individual observation."""
from collections import defaultdict
from statistics import median
from pathlib import Path
import math
import sys

runs = defaultdict(lambda: defaultdict(list))
schedule = "RPN NPR PNR RNP NRP PRN".split()
for line in Path(sys.argv[1]).read_text().splitlines():
    r, order, code, busy, key, value = line.split()
    assert schedule[int(r) - 1] == order and busy == str(int(r) % 2 == 0).lower()
    runs[int(r), code][key].append(float(value))
assert list(runs) == [(i, c) for i, order in enumerate(schedule, 1) for c in order]
rows = defaultdict(lambda: defaultdict(list))
for (i, code), metrics in runs.items():
    assert len(metrics['scroll']) == 128 and metrics['scroll.last'][0] >= 100
    for key, values in metrics.items():
        if key.endswith('readMiB') or key.endswith('.last'):
            continue
        if key.endswith('Bytes'):
            key = key[:-5] + 'MiB'
            values = [v / 1048576 for v in values]
        if key == 'scroll':
            rows['scroll.first'][code].append(values[0])
            values = values[1:]
        if key.endswith('turn') or key == 'scroll':
            assert len(values) == (127 if key == 'scroll' else 32)
            rows[key + '.p50'][code].append(median(values))
            rows[key + '.p95'][code].append(sorted(values)[math.ceil(.95 * len(values)) - 1])
        elif key in ('recent', 'manual', 'cloud'):
            assert len(values) == 3
            rows[key + '.first'][code].append(values[0])
            rows[key + '.warm'][code].append(median(values[1:]))
        else:
            assert len(values) == 1
            rows[key][code].append(values[0])
for values in rows.values():
    assert all(len(seq) == 6 for seq in values.values())
print('| 항목 | R | P | N |')
print('|---|---:|---:|---:|')
for key, values in rows.items():
    print('|', key, '|', ' | '.join(f'{median(values[c]):.3f}' if c in values else '—' for c in 'RPN'), '|')
print('\n### 주요 지표 6회 원값\n')
print('| 항목 | 코드 | 1 | 2 | 3 | 4 | 5 | 6 |')
print('|---|---|---:|---:|---:|---:|---:|---:|')
for key, values in rows.items():
    if key in ('scroll.first', 'scroll.p50', 'pdf.open', 'pdf.idle.turn.p95', 'manual.first', 'cancel') or \
            key.endswith(('heapMiB', 'busy.turn.p95', 'firstTurn', 'firstWrite', 'yields', 'fetch')):
        for c in 'RPN':
            if c in values:
                print('|', key, '|', c, '|', ' | '.join(f'{v:.3f}' for v in values[c]), '|')
print('\n### 메모리 비교 (MiB)\n')
print('앞의 표는 회차별 최대 표본의 중앙값입니다. 아래 차이는 각 회차 안에서 수신 중 최댓값에서 평시 최댓값을 뺀 뒤 중앙값을 구했습니다.\n')
print('| 대상 | 코드 | 평시 6회 최대 | 수신 6회 최대 | 회차 내 차이 중앙값 |')
print('|---|---|---:|---:|---:|')
for fmt in ('epub', 'pdf'):
    for kind in ('heap', 'cover', 'page', 'decode'):
        for code in 'RPN':
            idle, busy = (rows[f'{fmt}.{state}.{kind}MiB'][code] for state in ('idle', 'busy'))
            delta = median(b-a for a, b in zip(idle, busy))
            print(f'| {fmt}.{kind} | {code} | {max(idle):.3f} | {max(busy):.3f} | {delta:+.3f} |')
