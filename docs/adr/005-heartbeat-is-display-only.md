# ADR 005: The worker heartbeat is for display only

- **Status:** Accepted
- **Date:** 2026-12-20
- **Feature:** F3c (PRD FR-3.7, FR-3.9)

## Context

Operators need to see which workers are alive (`GET /api/v1/admin/workers`, later the dashboard). A tempting
extra use is "no heartbeat means the worker is dead, so take its jobs". That would make correctness depend
on a Redis key and a TTL, which golden rule 3 forbids: a network blip, a Redis restart or a long GC pause
would hand a live worker's job to someone else.

## Decision

Each worker writes `worker:{id}:hb` (JSON status, TTL 15 s, rewritten every 5 s). The key feeds the admin
list and nothing else. Job recovery uses the job lease and the fenced SQL update (ADR 003). A graceful
stop deletes the key; a crash lets it expire.

On shutdown the worker stops claiming and waits up to `cloudtask.worker.shutdown-grace` (30 s). Leases keep
being renewed during the wait. Jobs still running afterwards are interrupted, report nothing and stay
`RUNNING` until the lease expires. The F4 reaper recovers them.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Heartbeat for display, lease for recovery (chosen) | Redis can be wiped without losing or duplicating a job | Two signals that can disagree for up to one TTL |
| Recover a job when its worker's heartbeat is missing | Faster recovery than a 30 s lease | A Redis outage looks like every worker died. Needs the fence anyway |
| Worker registry table in PostgreSQL | Survives a Redis wipe | A write every 5 s per worker for a display feature |
| Fixed 5 s shutdown wait (F3a) | Simple | Cuts off normal jobs. Not configurable |

## Consequences

- `/admin/workers` can show a crashed worker for up to 15 s and can show `runningJobs` a few seconds old.
- The admin list uses SCAN with a key pattern, not KEYS. It is fine for tens of workers.
- Three time limits must nest: shutdown-grace (30 s) < `spring.lifecycle.timeout-per-shutdown-phase` (45 s) < container `stop_grace_period` (60 s). Otherwise Spring or Docker cuts the wait short.
- Until the F4 reaper exists, a killed worker's jobs stay `RUNNING` after their lease expires.
