#!/usr/bin/env bash
# kill -9 one of two workers while it is running jobs. The reaper must hand its jobs to the other one.
source "$(dirname "$0")/common.sh"

setup 2
seed --jobs 24 --duration-ms 8000 --workflows 2

wait_until 60 "select count(distinct locked_by) from jobs where status = 'RUNNING'" -ge 2
# A worker id is "<container hostname>-<6 characters>", and the hostname is the short container id.
victim="$(sql "select locked_by from jobs where status = 'RUNNING' limit 1")"
held="$(sql "select count(*) from jobs where status = 'RUNNING' and locked_by = '$victim'")"
echo "fault: SIGKILL worker $victim while it runs $held jobs"
docker kill --signal KILL "${victim%-*}" >/dev/null

assert_invariants
expect "the kill lost running attempts (WORKER_LOST)" \
    "$(sql "select count(*) from job_attempts where outcome = 'WORKER_LOST' and worker_id = '$victim'")" -ge 1
