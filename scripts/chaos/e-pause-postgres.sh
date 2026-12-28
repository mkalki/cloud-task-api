#!/usr/bin/env bash
# Freeze PostgreSQL for 20 s while jobs are being submitted and run.
source "$(dirname "$0")/common.sh"

setup 2
seed --jobs 100 --duration-ms 500 --workflows 3
seed --jobs 300 --duration-ms 1000 --pace-ms 200 &
load=$!

# Wait until the second load is arriving, so the pause hits submits as well as running jobs.
wait_until 60 "select count(*) from jobs" -ge 150
unfinished="$(sql "select count(*) from jobs where status not in ($TERMINAL)")"
echo "fault: pause PostgreSQL for 20 s with $unfinished jobs unfinished"
dc pause postgres >/dev/null 2>&1
sleep 20
dc unpause postgres >/dev/null 2>&1
wait "$load"

expect "work was in flight during the pause" "$unfinished" -ge 20
assert_invariants
