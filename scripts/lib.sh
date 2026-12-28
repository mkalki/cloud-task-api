# Shared by scripts/chaos and scripts/load. Source it, do not run it.
# Needs: bash, Docker Compose, Python 3, and a .env file in the repository root (see the README).

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
# Git Bash on Windows would otherwise rewrite arguments that look like paths.
export MSYS_NO_PATHCONV=1

if python3 -c "" >/dev/null 2>&1; then PY=python3; else PY=python; fi

PROJECT=cloudtask-harness

dc() {
    docker compose -p "$PROJECT" -f compose.yaml -f scripts/compose.harness.yaml "$@"
}

# Starts a stack with empty volumes. Only the harness project's volumes are removed.
fresh_stack() {
    local workers="$1"
    dc down -v --remove-orphans >/dev/null 2>&1 || true
    dc up -d --wait --wait-timeout 240 --scale worker="$workers" --scale scheduler="${SCHEDULERS:-1}" \
        postgres redis app scheduler worker >/dev/null 2>&1 \
        || { dc ps; dc logs --tail 50 app scheduler worker; echo "stack did not become healthy"; exit 1; }
}

build_image() {
    dc build app >/dev/null
}

teardown() {
    dc down -v --remove-orphans >/dev/null 2>&1 || true
}

# Runs one SQL statement and prints the bare result.
sql() {
    dc exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tA -v ON_ERROR_STOP=1 -c "$1"' _ "$1" \
        | tr -d '\r'
}

redis_cmd() {
    dc exec -T redis redis-cli "$@" | tr -d '\r'
}

# wait_until <seconds> <sql> <test operator> <number>, for example: wait_until 60 "select count(*) ..." -ge 5
wait_until() {
    local deadline=$((SECONDS + $1)) value
    while true; do
        value="$(sql "$2")"
        if [ "$value" "$3" "$4" ]; then return 0; fi
        if [ "$SECONDS" -ge "$deadline" ]; then
            echo "timed out: wanted $3 $4, last value $value, for: $2"
            return 1
        fi
        sleep 1
    done
}

TERMINAL="'SUCCEEDED','DEAD','CANCELLED','UPSTREAM_FAILED'"
