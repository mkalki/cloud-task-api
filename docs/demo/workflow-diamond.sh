#!/usr/bin/env bash
# F5 demo: a 4-step diamond workflow with the real handlers, on the Compose stack.
#
#            fetch (demo.work)
#           /                 \
#   clean (maintenance.cleanup)  report (tasks.daily-digest)     <- run in parallel
#           \                 /
#            notify (http.webhook)
#
# Needs: bash, curl, and the stack running (docker compose up -d --build).
# Works in Git Bash on Windows. No jq: the few values needed are cut out with sed.
#
# The webhook must reach a PUBLIC URL: the SSRF protection refuses private and loopback addresses,
# so a container on the Compose network cannot be the echo endpoint. The default is postman-echo.com.
# Override it with: WEBHOOK_URL=https://your-endpoint ./docs/demo/workflow-diamond.sh
set -euo pipefail

API="${API:-http://localhost:8080/api/v1}"
WEBHOOK_URL="${WEBHOOK_URL:-https://postman-echo.com/post}"
USERNAME="demo-$(date +%s)"
PASSWORD="Password123"

json_field() { sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p"; }

echo "1. Register and log in as $USERNAME"
curl -sf -X POST "$API/auth/register" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USERNAME\",\"password\":\"$PASSWORD\"}" > /dev/null
TOKEN=$(curl -sf -X POST "$API/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USERNAME\",\"password\":\"$PASSWORD\"}" | json_field accessToken)

echo "2. Submit the diamond workflow"
RESPONSE=$(curl -sf -X POST "$API/workflows" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d @- <<EOF
{
  "name": "diamond-demo",
  "jobs": [
    {"key": "fetch",  "type": "demo.work",           "payload": {"durationMs": 2000}},
    {"key": "clean",  "type": "maintenance.cleanup", "payload": {"olderThanDays": 30}},
    {"key": "report", "type": "tasks.daily-digest"},
    {"key": "notify", "type": "http.webhook",
     "payload": {"url": "$WEBHOOK_URL", "method": "POST", "body": {"event": "diamond-demo.finished"}}}
  ],
  "dependencies": [
    {"from": "fetch", "to": "clean"}, {"from": "fetch", "to": "report"},
    {"from": "clean", "to": "notify"}, {"from": "report", "to": "notify"}
  ]
}
EOF
)
WORKFLOW_ID=$(echo "$RESPONSE" | json_field id | head -n 1)
echo "   workflow $WORKFLOW_ID"

echo "3. Poll until the workflow is finished (at most 2 minutes)"
for i in $(seq 1 60); do
  BODY=$(curl -sf "$API/workflows/$WORKFLOW_ID" -H "Authorization: Bearer $TOKEN")
  STATUS=$(echo "$BODY" | sed -n 's/^{"id":"[^"]*","name":"[^"]*","status":"\([A-Z_]*\)".*/\1/p')
  JOBS=$(echo "$BODY" | grep -o '"key":"[^"]*","jobId":"[^"]*","type":"[^"]*","status":"[A-Z_]*"' \
    | sed 's/"key":"\([^"]*\)".*"status":"\([A-Z_]*\)"/\1=\2/' | tr '\n' ' ')
  echo "   [$i] workflow=$STATUS  $JOBS"
  if [ "$STATUS" != "RUNNING" ]; then
    break
  fi
  sleep 2
done

echo
echo "Final state:"
echo "$BODY"
echo
if [ "$STATUS" = "SUCCEEDED" ]; then
  echo "OK: the diamond workflow SUCCEEDED."
else
  echo "Workflow ended as $STATUS. Inspect a job with: curl -s $API/jobs/<jobId> -H \"Authorization: Bearer \$TOKEN\""
  exit 1
fi
