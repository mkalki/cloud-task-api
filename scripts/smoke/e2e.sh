#!/usr/bin/env bash
# End-to-end smoke test against a running stack (local Compose or the EC2 host).
#   1. registers a new user and logs in
#   2. submits a diamond workflow a -> (b, c) -> d of demo.work jobs
#   3. waits until the workflow is SUCCEEDED (fails fast on FAILED or CANCELLED)
#   4. asserts every job SUCCEEDED in exactly one attempt, that the attempt history shows one SUCCEEDED
#      run, and that d started only after both b and c had finished
#
# Usage:   scripts/smoke/e2e.sh [BASE_URL]          default BASE_URL: http://localhost:8080
# Env:     SMOKE_TIMEOUT_SECONDS (default 120)
# Needs:   bash, curl, python3. Creates one user named smoke-<random> on every run; nothing else is left behind
#          (its four jobs end SUCCEEDED and stay as history).
# Exit:    0 on success, 1 on any failed check, with the reason on stderr.

set -euo pipefail

BASE_URL="${1:-${BASE_URL:-http://localhost:8080}}"
TIMEOUT="${SMOKE_TIMEOUT_SECONDS:-120}"
API="$BASE_URL/api/v1"

if python3 -c "" >/dev/null 2>&1; then PY=python3; else PY=python; fi

fail() { echo "SMOKE FAILED: $*" >&2; exit 1; }

# json <python expression on the parsed body "d"> : reads JSON on stdin and prints the expression.
json() { "$PY" -c "import json,sys; d=json.load(sys.stdin); print($1)"; }

# request METHOD PATH [BODY]: sets the globals STATUS (HTTP status) and REPLY (body); prints nothing.
# Never call it inside $(...): a command substitution runs in a subshell and STATUS would be lost.
request() {
    local method="$1" path="$2" body="${3:-}"
    local args=(-sS -o /tmp/smoke-body.$$ -w '%{http_code}' -X "$method" -H 'Content-Type: application/json')
    [ -n "${TOKEN:-}" ] && args+=(-H "Authorization: Bearer $TOKEN")
    [ -n "$body" ] && args+=(--data "$body")
    STATUS="$(curl "${args[@]}" "$API$path")" || fail "$method $path: no connection to $BASE_URL"
    REPLY="$(cat /tmp/smoke-body.$$)"
    rm -f /tmp/smoke-body.$$
}

echo "smoke: target $BASE_URL"

# ---------- 1. user ----------
USERNAME="smoke-$(date +%s)-$RANDOM"
# Random, never printed. Meets the register rules: upper, lower, digit, 8+ characters.
PASSWORD="Sm0ke$("$PY" -c 'import secrets; print(secrets.token_hex(12))')"
CREDENTIALS="{\"username\": \"$USERNAME\", \"password\": \"$PASSWORD\"}"

request POST /auth/register "$CREDENTIALS"
[ "$STATUS" = "201" ] || fail "register answered $STATUS"
request POST /auth/login "$CREDENTIALS"
LOGIN="$REPLY"
[ "$STATUS" = "200" ] || fail "login answered $STATUS"
TOKEN="$(printf '%s' "$LOGIN" | json 'd["accessToken"]')"
echo "smoke: registered $USERNAME"

# ---------- 2. diamond ----------
WORKFLOW='{"name": "smoke-diamond",
  "jobs": [
    {"key": "a", "type": "demo.work", "payload": {"durationMs": 200}, "maxAttempts": 3},
    {"key": "b", "type": "demo.work", "payload": {"durationMs": 200}, "maxAttempts": 3},
    {"key": "c", "type": "demo.work", "payload": {"durationMs": 200}, "maxAttempts": 3},
    {"key": "d", "type": "demo.work", "payload": {"durationMs": 200}, "maxAttempts": 3}],
  "dependencies": [{"from": "a", "to": "b"}, {"from": "a", "to": "c"},
                   {"from": "b", "to": "d"}, {"from": "c", "to": "d"}]}'
request POST /workflows "$WORKFLOW"
CREATED="$REPLY"
[ "$STATUS" = "201" ] || fail "workflow submit answered $STATUS: $CREATED"
WORKFLOW_ID="$(printf '%s' "$CREATED" | json 'd["id"]')"
echo "smoke: submitted workflow $WORKFLOW_ID"

# ---------- 3. wait ----------
deadline=$((SECONDS + TIMEOUT))
while true; do
    request GET "/workflows/$WORKFLOW_ID"
    BODY="$REPLY"
    [ "$STATUS" = "200" ] || fail "workflow read answered $STATUS"
    WF_STATUS="$(printf '%s' "$BODY" | json 'd["status"]')"
    case "$WF_STATUS" in
        SUCCEEDED) break ;;
        FAILED|CANCELLED) fail "workflow ended $WF_STATUS: $(printf '%s' "$BODY" | json '[(j["key"], j["status"]) for j in d["jobs"]]')" ;;
    esac
    [ "$SECONDS" -lt "$deadline" ] || fail "workflow still $WF_STATUS after ${TIMEOUT}s (is a worker running?): $(printf '%s' "$BODY" | json '[(j["key"], j["status"]) for j in d["jobs"]]')"
    sleep 1
done
echo "smoke: workflow SUCCEEDED in about $((SECONDS - deadline + TIMEOUT))s"

# ---------- 4. attempts and order ----------
for key in a b c d; do
    JOB_ID="$(printf '%s' "$BODY" | json "[j['jobId'] for j in d['jobs'] if j['key'] == '$key'][0]")"
    request GET "/jobs/$JOB_ID"
    JOB="$REPLY"
    [ "$STATUS" = "200" ] || fail "job $key read answered $STATUS"
    CHECK="$(printf '%s' "$JOB" | json "'ok' if d['status'] == 'SUCCEEDED' and d['attempt'] == 1 and len(d['attempts']) == 1 and d['attempts'][0]['outcome'] == 'SUCCEEDED' else 'status=%s attempt=%s attempts=%s' % (d['status'], d['attempt'], [a['outcome'] for a in d['attempts']])")"
    [ "$CHECK" = "ok" ] || fail "job $key: expected SUCCEEDED in one attempt, got $CHECK"
    echo "smoke: job $key SUCCEEDED, attempt 1, one attempt row"
done

# Timestamps are parsed, not compared as text: "...:05Z" and "...:05.1Z" do not sort correctly as strings.
# Written for Python 3.9 (Amazon Linux 2023), whose fromisoformat accepts neither "Z" nor 1-5 fraction digits.
ORDER="$(printf '%s' "$BODY" | "$PY" -c '
import json, sys
from datetime import datetime, timezone

def ts(text):
    text = text.rstrip("Z")
    whole, _, fraction = text.partition(".")
    micros = int((fraction + "000000")[:6])
    return datetime.strptime(whole, "%Y-%m-%dT%H:%M:%S").replace(microsecond=micros, tzinfo=timezone.utc)

jobs = {j["key"]: j for j in json.load(sys.stdin)["jobs"]}
ok = (ts(jobs["a"]["finishedAt"]) <= min(ts(jobs[k]["startedAt"]) for k in "bc")
      and max(ts(jobs[k]["finishedAt"]) for k in "bc") <= ts(jobs["d"]["startedAt"]))
print("ok" if ok else "out of order")
')"
[ "$ORDER" = "ok" ] || fail "dependency order was not respected"
echo "smoke: dependency order respected (a before b and c, both before d)"

echo "SMOKE PASSED"
