#!/usr/bin/env python3
"""Summarizes one load-test run for scripts/load/run.sh. Prints one CSV fragment:

  promote_batches,promote_batch_avg,promote_ms_per_job,scheduled_avg,ready_avg,processing_avg,top_waits,mem_min_available_mb

Inputs:
  probe file      lines "Q <epoch> <scheduled> <ready> <processing>", "W <epoch> <wait>=<count> ...",
                  "M <epoch> <MemAvailable kB> <SwapFree kB>"
  scheduler log   docker logs of the scheduler (timestamps first on each line)
  start epoch     only promoter lines after this moment count
"""
import collections
import datetime
import sys

probe_path, log_path, start = sys.argv[1], sys.argv[2], float(sys.argv[3])

# A promote run logs one "job queued" line per job, then sleeps poll-interval. A gap of more than
# 500 ms between two lines therefore starts a new run (batch).
times = []
with open(log_path, encoding="utf-8", errors="replace") as log:
    for line in log:
        if "JobPromoter" not in line or "job queued" not in line:
            continue
        try:
            stamp = datetime.datetime.fromisoformat(line.split()[0].replace("Z", "+00:00")).timestamp()
        except ValueError:
            continue
        if stamp >= start:
            times.append(stamp)

batches = []
for stamp in sorted(times):
    if batches and stamp - batches[-1][-1] <= 0.5:
        batches[-1].append(stamp)
    else:
        batches.append([stamp])
full = [b for b in batches if len(b) > 1]
batch_avg = sum(len(b) for b in batches) / len(batches) if batches else 0
# Time per promoted job inside a run: (last line - first line) / (jobs - 1).
per_job_ms = (sum((b[-1] - b[0]) for b in full) / sum(len(b) - 1 for b in full) * 1000) if full else 0

queues = []
waits = collections.Counter()
wait_samples = 0
memory = []
with open(probe_path, encoding="utf-8", errors="replace") as probe:
    for line in probe:
        parts = line.split()
        if not parts:
            continue
        if parts[0] == "Q" and len(parts) >= 5:
            scheduled, ready, processing = (int(x) for x in parts[2:5])
            if scheduled + ready + processing > 0:
                queues.append((scheduled, ready, processing))
        elif parts[0] == "W":
            wait_samples += 1
            for item in parts[2:]:
                name, _, count = item.rpartition("=")
                if name:
                    waits[name] += int(count)
        elif parts[0] == "M" and len(parts) >= 3:
            memory.append(int(parts[2]) // 1024)


def average(index):
    return round(sum(q[index] for q in queues) / len(queues)) if queues else 0


# Average number of active client backends in each wait state per sample (CPU = not waiting).
top = " ".join("%s %.2f" % (name, count / wait_samples) for name, count in waits.most_common(4)) if wait_samples else ""
print("%d,%.0f,%.1f,%d,%d,%d,%s,%s" % (
    len(batches), batch_avg, per_job_ms, average(0), average(1), average(2), top,
    min(memory) if memory else ""))
