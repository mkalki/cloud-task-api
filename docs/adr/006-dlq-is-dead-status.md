# ADR 006: The dead-letter queue is the DEAD status in PostgreSQL

- **Status:** Accepted
- **Date:** 2026-12-20
- **Feature:** F4 (PRD FR-4.3, FR-4.4)

## Context

A job that used all its attempts, or failed with a permanent error, must be kept where an operator can look at it,
retry it or delete it. Redis is disposable (golden rule 1), so a dead job cannot live only there.

## Decision

A dead job is a row in `jobs` with `status = 'DEAD'`, its `last_error` and all its `job_attempts`. There is no separate
queue structure. `GET /api/v1/admin/jobs?status=DEAD` is a filtered, paged SELECT. An admin retry is one conditional
update (`DEAD` to `PENDING`, `attempt = 0`, `run_at = now`) followed by a best-effort `ZADD` to `jobs:scheduled`. An admin delete removes
a `DEAD` row (attempts go with it through `ON DELETE CASCADE`) and refuses every other status with 409.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| DEAD status in PostgreSQL (chosen) | Queryable, auditable, survives a Redis wipe, no second copy to keep in sync | Dead rows count toward table size until deleted (maintenance.cleanup removes old ones) |
| Redis ZSET or list of dead ids | Fast to list | Lost on a Redis wipe. Needs a reconciler rule to rebuild it, which would be a query on status DEAD anyway |
| Separate `dead_jobs` table | Keeps the hot table small | A move between tables is two writes that must be atomic, and the history is split |

## Consequences

- Admin retry resets `attempt` to 0. Old attempt rows stay as history, so `attempt_no` restarts at 1. `GET /jobs/{id}` orders attempts by `started_at`, then `id`, which is the order they happened.
- A retry does not count against `cloudtask.jobs.max-active-per-user`. The cap limits what users submit; an operator action must not fail with 429.
- The admin list leaves the payload out, because it may hold the owner's personal data.
- Delete is allowed for DEAD only. Any other status may still run or be needed by a workflow (F5).
