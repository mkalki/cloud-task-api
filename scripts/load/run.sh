#!/usr/bin/env bash
# Load test: for each worker count and job count, start a fresh stack, warm it up, submit demo.work jobs and
# measure. Appends one CSV line per run to $OUT (default target/load/results.csv) and keeps the raw probe data
# and the scheduler log of each run in target/load/runs/.
#
#   bash scripts/load/run.sh                                   # workers 1 2 3 5, jobs 1000 5000 10000, a burst
#   WORKERS="2" JOBS="1000" bash scripts/load/run.sh           # a single run
#   RUNS=3 WORKERS="1 2 3" JOBS="1000 5000" bash scripts/load/run.sh
#   RATE=20 WORKERS="1 3" JOBS=1000 LABEL=fixed-rate bash scripts/load/run.sh    # 20 submits/s, below saturation
#   DELAY=90 WORKERS=3 JOBS=5000 LABEL=drain bash scripts/load/run.sh   # all jobs due at once, after the submits
#
# Settings that can be changed per run (harness only, see scripts/compose.harness.yaml):
#   WORKER_CONCURRENCY (default 4), SCHEDULERS (1), PROMOTE_BATCH_SIZE (100), POLL_INTERVAL (PT1S),
#   PG_SYNCHRONOUS_COMMIT (on; "off" is an EXPERIMENT that can lose commits on a crash, never for production)
#
# Latency and jobs/s count from the moment a job became runnable: created_at, or run_at when DELAY is set.
source "$(dirname "$0")/../lib.sh"

WORKERS="${WORKERS:-1 2 3 5}"
JOBS="${JOBS:-1000 5000 10000}"
RUNS="${RUNS:-1}"
RATE="${RATE:-0}"
DELAY="${DELAY:-0}"
DURATION_MS="${DURATION_MS:-50}"
LABEL="${LABEL:-burst}"
OUT="${OUT:-target/load/results.csv}"
export WORKER_CONCURRENCY="${WORKER_CONCURRENCY:-4}"
export PROMOTE_BATCH_SIZE="${PROMOTE_BATCH_SIZE:-100}"
export POLL_INTERVAL="${POLL_INTERVAL:-PT1S}"
export PG_SYNCHRONOUS_COMMIT="${PG_SYNCHRONOUS_COMMIT:-on}"

RUN_DIR="$(dirname "$OUT")/runs"
mkdir -p "$RUN_DIR"
[ -f "$OUT" ] || echo "label,run,workers,concurrency,promote_batch,poll_interval,sync_commit,jobs,rate_target,submit_rate,submit_p50_ms,submit_p95_ms,submit_p99_ms,slow_submits,new_connections,submit_p99_reused_ms,e2e_p50_s,e2e_p95_s,e2e_p99_s,jobs_per_s,not_succeeded,commits_per_job,commits_per_s,wal_fsyncs_per_job,wal_fsync_avg_ms,promote_batches,promote_batch_avg,promote_ms_per_job,scheduled_avg,ready_avg,processing_avg,top_waits,mem_min_available_mb,cpu_avg_peak_pct" >"$OUT"

samplers=()
cleanup() {
    for pid in "${samplers[@]}"; do kill "$pid" 2>/dev/null || true; done
    teardown
}
trap cleanup EXIT

# Transactions committed, and WAL fsync count and time (ms) since the server started.
pg_counters() {
    sql "select (select xact_commit from pg_stat_database where datname = current_database())
        || ',' || coalesce(sum(fsyncs), 0) || ',' || coalesce(sum(fsync_time), 0)
        from pg_stat_io where object = 'wal'"
}

WAITS_SQL="select coalesce(string_agg(w || '=' || n, ' '), '') from (
    select coalesce(wait_event_type, 'CPU') || ':' || coalesce(wait_event, '-') as w, count(*) as n
    from pg_stat_activity where backend_type = 'client backend' and state = 'active'
    and pid <> pg_backend_pid() group by 1) s"

# The probes run as one long-lived loop inside each container: a "docker exec" per sample costs enough CPU on
# this laptop to lower the throughput being measured. Once a second: PostgreSQL wait events and the free memory
# of the Docker VM (/proc/meminfo in a container shows the whole VM), and the three Redis queue depths.
start_probes() {
    local file="$1"
    dc exec -T -e WAITS_SQL="$WAITS_SQL" postgres sh -c 'while true; do
        echo "W $(date +%s) $(psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tA -c "$WAITS_SQL")"
        echo "M $(date +%s) $(awk "/^MemAvailable|^SwapFree/ {printf \"%s \", \$2}" /proc/meminfo)"
        sleep 1; done' >>"$file" 2>/dev/null &
    samplers=($!)
    dc exec -T redis sh -c 'while true; do
        echo "Q $(date +%s) $(redis-cli zcard jobs:scheduled) $(redis-cli zcard jobs:ready) $(redis-cli zcard jobs:processing)"
        sleep 1; done' >>"$file" 2>/dev/null &
    samplers+=($!)
}

# One streaming "docker stats" process instead of one per sample.
start_stats() {
    docker stats --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' >>"$1" 2>/dev/null &
    samplers+=($!)
}

stop_samplers() {
    for pid in "${samplers[@]}"; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
    samplers=()
    # The loops inside the containers end with their "docker exec" session; this makes sure.
    dc exec -T postgres pkill -f "sleep 1; done" >/dev/null 2>&1 || true
    dc exec -T redis pkill -f "sleep 1; done" >/dev/null 2>&1 || true
}

[ "${SKIP_BUILD:-0}" = 1 ] || build_image

for run in $(seq 1 "$RUNS"); do
for workers in $WORKERS; do
    for jobs in $JOBS; do
        name="$LABEL-w$workers-c$WORKER_CONCURRENCY-s${SCHEDULERS:-1}-j$jobs-r$run"
        echo "== $name"
        fresh_stack "$workers"

        # Warm-up: the first requests on a cold JVM would distort the percentiles.
        "$PY" scripts/load/client.py bench --jobs 300 --duration-ms "$DURATION_MS" >/dev/null
        wait_until 180 "select count(*) from jobs where status not in ($TERMINAL)" -eq 0

        mark="$(sql "select now()")"
        start_epoch="$(sql "select extract(epoch from now())")"
        before="$(pg_counters)"
        : >"$RUN_DIR/$name.probe"
        : >"$RUN_DIR/$name.stats"
        # PROBES=0 measures without the samplers, to see what they cost.
        if [ "${PROBES:-1}" = 1 ]; then
            start_probes "$RUN_DIR/$name.probe"
            start_stats "$RUN_DIR/$name.stats"
        fi

        rate_args=()
        [ "$RATE" = 0 ] || rate_args=(--rate "$RATE")
        [ "$DELAY" = 0 ] || rate_args+=(--delay-seconds "$DELAY")
        submit="$("$PY" scripts/load/client.py bench --jobs "$jobs" --duration-ms "$DURATION_MS" "${rate_args[@]}" \
            --latency-file "$RUN_DIR/$name.submits.csv")"
        wait_until 1200 "select count(*) from jobs where status not in ($TERMINAL)" -eq 0

        stop_samplers
        after="$(pg_counters)"
        end_epoch="$(sql "select extract(epoch from now())")"
        dc logs --no-log-prefix scheduler >"$RUN_DIR/$name.scheduler.log" 2>&1 || true
        dc logs --no-log-prefix app 2>&1 | grep -iE "could not enqueue|RedisCommandTimeout|timed out|Exception" \
            >"$RUN_DIR/$name.app-errors.log" || true

        latency="$(sql "select concat_ws(',',
            round(percentile_cont(0.50) within group (order by extract(epoch from finished_at - since))::numeric, 2),
            round(percentile_cont(0.95) within group (order by extract(epoch from finished_at - since))::numeric, 2),
            round(percentile_cont(0.99) within group (order by extract(epoch from finished_at - since))::numeric, 2),
            round((count(*) / extract(epoch from max(finished_at) - min(since)))::numeric, 1),
            count(*) filter (where status <> 'SUCCEEDED'))
            from (select *, greatest(created_at, run_at) as since from jobs where created_at > '$mark') j")"
        submit_csv="$(echo "$submit" | "$PY" -c 'import json,sys; d=json.load(sys.stdin); print(d["rate"],d["p50"],d["p95"],d["p99"],d["slow"],d["new_connections"],d["p99_reused"],sep=",")' | tr -d '\r')"
        database="$("$PY" -c 'import sys
b = [float(x) for x in sys.argv[1].split(",")]
a = [float(x) for x in sys.argv[2].split(",")]
jobs, seconds = float(sys.argv[3]), float(sys.argv[5]) - float(sys.argv[4])
commits, fsyncs, fsync_ms = a[0] - b[0], a[1] - b[1], a[2] - b[2]
print("%.1f,%.0f,%.2f,%.2f" % (commits / jobs, commits / seconds, fsyncs / jobs, fsync_ms / fsyncs if fsyncs else 0))' \
            "$before" "$after" "$jobs" "$start_epoch" "$end_epoch" | tr -d '\r')"
        probe="$("$PY" scripts/load/analyze.py "$RUN_DIR/$name.probe" "$RUN_DIR/$name.scheduler.log" "$start_epoch" | tr -d '\r')"
        cpu="$("$PY" scripts/load/summarize.py "$RUN_DIR/$name.stats" | tr -d '\r')"

        echo "$LABEL,$run,$workers,$WORKER_CONCURRENCY,$PROMOTE_BATCH_SIZE,$POLL_INTERVAL,$PG_SYNCHRONOUS_COMMIT,$jobs,$RATE,$submit_csv,$latency,$database,$probe,$cpu" | tee -a "$OUT"
    done
done
done
