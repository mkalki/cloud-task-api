# Shared by the chaos scripts: setup, the invariant checks and the PASS/FAIL line.
source "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"

SCENARIO="$(basename "$0" .sh)"
# A relative path: Git Bash and a Windows Python do not agree on where /tmp is.
mkdir -p target/chaos
ACCEPTED="target/chaos/$SCENARIO.ids"
: >"$ACCEPTED"
FAILURES=0

finish() {
    local code=$?
    if [ "$code" -ne 0 ] || [ "$FAILURES" -ne 0 ]; then
        echo "FAIL $SCENARIO"
        [ "${KEEP_STACK:-0}" = 1 ] || teardown
        rm -f "$ACCEPTED"
        exit 1
    fi
    echo "PASS $SCENARIO"
    [ "${KEEP_STACK:-0}" = 1 ] || teardown
    rm -f "$ACCEPTED"
}
trap finish EXIT

setup() {
    echo "== $SCENARIO"
    [ "${SKIP_BUILD:-0}" = 1 ] || build_image
    fresh_stack "${1:-2}"
}

seed() {
    "$PY" scripts/load/client.py seed --out "$ACCEPTED" "$@"
}

# expect <label> <actual> <test operator> <number>
expect() {
    if [ "$2" "$3" "$4" ]; then
        echo "  ok    $1 ($2)"
    else
        echo "  WRONG $1: got $2, wanted $3 $4"
        FAILURES=$((FAILURES + 1))
    fi
}

# The invariants of PRD F8, checked after every fault.
assert_invariants() {
    echo "waiting for every job to finish..."
    wait_until "${1:-300}" "select count(*) from jobs where status not in ($TERMINAL)" -eq 0 || {
        sql "select status, count(*) from jobs group by status"
        FAILURES=$((FAILURES + 1))
    }

    local accepted missing
    accepted="$(wc -l < "$ACCEPTED" | tr -d ' ')"
    missing="$(comm -23 <(sort "$ACCEPTED") <(sql "select id from jobs" | sort) | wc -l | tr -d ' ')"
    echo "  jobs accepted by the API (standalone): $accepted, rows in the database: $(sql "select count(*) from jobs")"
    expect "no accepted job is missing" "$missing" -eq 0
    expect "every job SUCCEEDED" "$(sql "select count(*) from jobs where status <> 'SUCCEEDED'")" -eq 0
    expect "no job has two SUCCEEDED attempts" "$(sql "select count(*) from (select job_id from job_attempts
        where outcome = 'SUCCEEDED' group by job_id having count(*) > 1) d")" -eq 0
    expect "every SUCCEEDED job has its SUCCEEDED attempt" "$(sql "select count(*) from jobs j
        where j.status = 'SUCCEEDED' and not exists (select 1 from job_attempts a
        where a.job_id = j.id and a.outcome = 'SUCCEEDED')")" -eq 0
    expect "no child started before its parent succeeded" "$(sql "select count(*) from job_dependencies d
        join job_attempts c on c.job_id = d.job_id
        where not exists (select 1 from job_attempts p where p.job_id = d.depends_on_job_id
        and p.outcome = 'SUCCEEDED' and p.finished_at <= c.started_at)")" -eq 0
}
