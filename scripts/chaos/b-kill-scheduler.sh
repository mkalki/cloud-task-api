#!/usr/bin/env bash
# Kill the scheduler for 60 s. Nothing is promoted meanwhile; after the restart everything must still run.
source "$(dirname "$0")/common.sh"

setup 2
seed --jobs 40 --duration-ms 1000 --workflows 3
seed --jobs 40 --duration-ms 200 --delay-seconds 30

echo "fault: SIGKILL the scheduler for 60 s"
dc kill --signal KILL scheduler >/dev/null 2>&1
sleep 55
# The delayed jobs are due by now. Without a scheduler they must still be waiting.
expect "due jobs stay PENDING while the scheduler is down" \
    "$(sql "select count(*) from jobs where status = 'PENDING' and run_at < now()")" -ge 40
sleep 5
dc start scheduler >/dev/null 2>&1

assert_invariants
