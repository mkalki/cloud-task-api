#!/usr/bin/env python3
"""Median, minimum and maximum of repeated load-test runs.

  python scripts/load/median.py target/load/f8.csv repeat

Groups the rows with the given label by workers and jobs, and prints one Markdown table row per group.
"""
import csv
import statistics
import sys

path, label = sys.argv[1], sys.argv[2]
columns = ["jobs_per_s", "submit_rate", "submit_p99_ms", "e2e_p50_s", "e2e_p95_s", "e2e_p99_s"]

groups = {}
with open(path, encoding="utf-8") as results:
    for row in csv.DictReader(results):
        if row["label"] == label:
            groups.setdefault((int(row["workers"]), int(row["jobs"])), []).append(row)

print("| Workers | Jobs | Runs | " + " | ".join(columns) + " | Not succeeded |")
print("|---" * (len(columns) + 4) + "|")
for (workers, jobs), rows in sorted(groups.items()):
    cells = []
    for column in columns:
        values = [float(r[column]) for r in rows]
        cells.append("%g (%g-%g)" % (statistics.median(values), min(values), max(values)))
    failed = sum(int(r["not_succeeded"]) for r in rows)
    print("| %d | %d | %d | %s | %d |" % (workers, jobs, len(rows), " | ".join(cells), failed))
