#!/usr/bin/env python3
"""Reads "name,cpu%,memory" lines of docker stats and prints, per service, average/peak CPU and peak memory.

CPU is in percent of one core (100 = one core busy), summed over the replicas of a service: for "worker" the
average is the sum of each replica's average, and the peak is the sum of each replica's peak.
Memory is the highest sample of one replica, in MiB.
"""
import re
import sys

UNITS = {"B": 1 / 1048576, "KiB": 1 / 1024, "MiB": 1, "GiB": 1024}

samples = {}
with open(sys.argv[1], encoding="utf-8", errors="replace") as stats:
    for line in stats:
        # A streaming "docker stats" starts each refresh with terminal escape codes.
        line = re.sub(r"\x1b\[[0-9;]*[A-Za-z]", "", line)
        if not line.startswith("cloudtask-harness-"):
            continue
        parts = line.strip().split(",")
        if len(parts) < 3 or not parts[1].endswith("%"):
            continue
        # cloudtask-harness-worker-3 -> worker-3 -> worker
        service = re.sub(r"-\d+$", "", parts[0].replace("cloudtask-harness-", ""))
        used = re.match(r"([\d.]+)(\w+)", parts[2].split("/")[0].strip())
        mib = float(used.group(1)) * UNITS.get(used.group(2), 0) if used else 0
        samples.setdefault(service, {}).setdefault(parts[0], []).append((float(parts[1][:-1]), mib))

result = []
for service in ("app", "scheduler", "worker", "postgres", "redis"):
    containers = samples.get(service, {}).values()
    if containers:
        average = sum(sum(c for c, _ in values) / len(values) for values in containers)
        peak = sum(max(c for c, _ in values) for values in containers)
        memory = max(m for values in containers for _, m in values)
        result.append("%s %.0f/%.0f %.0fMiB" % (service, average, peak, memory))
print("; ".join(result))
