#!/usr/bin/env bash
# The F8 measurement suite behind docs/BENCHMARKS.md, in the order it was run. Results: target/load/f8.csv.
# Takes about two and a half hours on the laptop described in BENCHMARKS.md.
set -u
cd "$(dirname "$0")/../.."
export OUT=target/load/f8.csv SKIP_BUILD=1
run() { env "$@" bash scripts/load/run.sh; }

bash -c 'source scripts/lib.sh; build_image'

# Plateau diagnosis, burst: one worker with more threads (done first, see BENCHMARKS.md), then a second
# scheduler and an EXPERIMENT without synchronous commit.
#   run LABEL=conc8 WORKER_CONCURRENCY=8 WORKERS=1 JOBS=5000
#   run LABEL=conc16 WORKER_CONCURRENCY=16 WORKERS=1 JOBS=5000
#   run LABEL=schedulers2 SCHEDULERS=2 WORKERS=3 JOBS=5000
#   run LABEL=EXPERIMENT-sync-commit-off PG_SYNCHRONOUS_COMMIT=off WORKERS=3 JOBS=5000

# Plateau diagnosis, drain: all 5000 jobs become due 90 s after the submits start, so submitting does not compete
# with running them. jobs/s is then the processing rate alone.
run LABEL=drain DELAY=90 WORKERS="1 3" JOBS=5000
run LABEL=drain-schedulers2 DELAY=90 SCHEDULERS=2 WORKERS=3 JOBS=5000
run LABEL=drain-EXPERIMENT-sync-commit-off DELAY=90 PG_SYNCHRONOUS_COMMIT=off WORKERS=3 JOBS=5000

# Below saturation: 20 submits per second.
run LABEL=rate20 RATE=20 WORKERS="1 3" JOBS=1000

# Repeats for the medians.
run LABEL=repeat RUNS=3 WORKERS="1 2 3" JOBS="1000 5000"

# Five workers, with the memory of the Docker VM recorded.
run LABEL=w5 WORKERS=5 JOBS=5000
