#!/usr/bin/env bash
# The same Idempotency-Key submitted 50 times at once: exactly one job, one 201, forty-nine 200s.
source "$(dirname "$0")/common.sh"

setup 2
echo "fault: 50 concurrent submits with one Idempotency-Key"
"$PY" scripts/load/client.py idem --requests 50 --out "$ACCEPTED" || FAILURES=$((FAILURES + 1))

expect "exactly one job row" "$(sql "select count(*) from jobs")" -eq 1
assert_invariants
expect "the job ran once" "$(sql "select count(*) from job_attempts")" -eq 1
