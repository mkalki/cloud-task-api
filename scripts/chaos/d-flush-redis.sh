#!/usr/bin/env bash
# Wipe Redis mid-load. The reconciler must rebuild the queues from PostgreSQL.
source "$(dirname "$0")/common.sh"

setup 2
seed --jobs 400 --duration-ms 500 --workflows 3
seed --jobs 20 --duration-ms 200 --delay-seconds 45

wait_until 60 "select count(*) from jobs where status = 'SUCCEEDED'" -ge 20
keys="$(redis_cmd dbsize)"
echo "fault: FLUSHALL with $keys keys and $(sql "select count(*) from jobs where status not in ($TERMINAL)") jobs unfinished"
redis_cmd flushall >/dev/null

assert_invariants
expect "Redis had data to lose" "$keys" -ge 1
expect "the reconciler restored queued jobs" \
    "$(dc logs scheduler 2>&1 | grep -c 'reconciled queues: ' || true)" -ge 1
