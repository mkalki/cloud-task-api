#!/usr/bin/env bash
# Restart Redis (AOF on) while jobs are being submitted and run.
source "$(dirname "$0")/common.sh"

setup 2
seed --jobs 100 --duration-ms 500 --workflows 3
seed --jobs 300 --duration-ms 500 --pace-ms 200 &
load=$!

wait_until 60 "select count(*) from jobs where status = 'SUCCEEDED'" -ge 20
before="$(docker inspect -f '{{.State.StartedAt}}' "$(dc ps -q redis)")"
echo "fault: restart Redis with $(sql "select count(*) from jobs where status not in ($TERMINAL)") jobs unfinished"
dc restart redis >/dev/null 2>&1
after="$(docker inspect -f '{{.State.StartedAt}}' "$(dc ps -q redis)")"
wait "$load"

expect "Redis really restarted" "$([ "$before" != "$after" ] && echo 1 || echo 0)" -eq 1
assert_invariants
