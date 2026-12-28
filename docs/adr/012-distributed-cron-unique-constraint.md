# ADR 012: Distributed cron without leader election (unique constraint as the arbiter)

- **Status:** Accepted
- **Date:** 2026-12-28
- **Feature:** F9 (PRD FR-9.1 to FR-9.3)

The F9 prompt calls this "ADR 008". Number 008 was already taken by F5 (dependency counter), and 009 to 011 by F6 and
F7, so it is 012.

## Context
Recurring schedules must create one job per fire time, however many scheduler instances run. Two instances poll the
same table at about the same moment, both see a schedule that is due, and both want to fire it. A crashed instance must
not leave a schedule stuck, and a system that was down for a day must not create a day's worth of jobs when it returns.

## Decision
No leader. Every instance polls every schedule whose `next_fire_at <= now`. For each one it runs a single short
transaction:

1. `INSERT INTO schedule_fires (schedule_id, fire_time, ...) ON CONFLICT (schedule_id, fire_time) DO NOTHING`.
   `UNIQUE (schedule_id, fire_time)` lets exactly one instance insert. The second insert waits for the first
   transaction, then inserts nothing.
2. `UPDATE recurring_schedules SET next_fire_at = <next> WHERE id = ? AND next_fire_at = <value we read>`.
   If it matches no row, another instance advanced the schedule first (its clock was a little later and it picked a
   different fire time). The transaction rolls back, so our claim does not stay either.

Only the instance whose insert succeeded creates the job, through the normal submit path
(`JobService.submitForOwner`) with the Idempotency-Key `schedule:<scheduleId>:<fireTimeMillis>`. The fire row and the
new `next_fire_at` are committed together, so there is no state where a fire is claimed but the schedule still looks
due.

**Missed runs.** The instance walks the cron from `next_fire_at` up to `now` and fires once, for the latest time that
is `<= now`. `next_fire_at` becomes the first occurrence after `now`. A day of downtime on an every-minute schedule
gives one job (the log line says `skippedFires=1439`).

**Crash between the claim and the job.** The fire row then has `job_id IS NULL`. Every poll looks for such rows that
are older than 30 s (and younger than 10 min) and creates the job. The Idempotency-Key makes this safe: a job that
already exists is returned, never duplicated. A fire that can never succeed (active-job limit reached, template no
longer valid) is marked with `skipped_reason` so it is not retried. A fire that still has no job when the 10 min window
ends (the submit kept failing) is also marked skipped (`job not created within the repair window`), so no fire stays
open for ever (F9 audit, F9-A2).

## Alternatives considered
| Option | Pros | Cons |
|---|---|---|
| A (chosen) unique `(schedule_id, fire_time)` row per fire | No new infrastructure. Correct under any number of instances and any clock skew. The database already decides one winner | One extra insert per fire. Needs the repair step for the crash window |
| B leader election (Redis lock, ZooKeeper) | Only one instance polls | Violates "correctness never depends on a Redis lock or TTL". Failover delay. More moving parts |
| C `SELECT ... FOR UPDATE SKIP LOCKED` on the schedule row | Also one winner, no extra table | No record of which fires happened. Does not survive a crash between claim and job without extra state. Hides the arbiter inside a lock instead of a visible constraint |
| D Redis `SET NX` per fire | Fast | Redis is disposable. A flush would allow a second fire |
| E Quartz or JobRunr | Mature | Forbidden dependency (AGENTS.md rule 10) |

## Consequences
- Scheduler instances need no coordination and can be added or removed freely.
- Fire times are exact cron occurrences, so two instances with slightly different clocks still agree on the
  `fire_time` value in the normal case. If they disagree, the conditional update on `next_fire_at` stops the second.
- `schedule_fires` grows by one row per fire. It is deleted with the schedule (`ON DELETE CASCADE`). Pruning old rows
  of long-lived schedules is not done yet.
- The minimum interval between fires is 1 minute (`cloudtask.schedules.min-interval`), so a catch-up loop over a long
  outage stays short.
- Daylight saving (changed by the F9 audit, F9-A1): `CronSchedule` matches the cron against the **wall-clock time**
  (`LocalDateTime`) of the schedule's IANA zone, and the JDK turns the match into an instant, which is stored in UTC.
  The rule is "every matching wall-clock time fires once". A daily 09:00 Berlin schedule fires at 08:00Z before the
  spring change and 07:00Z after it. A time inside the skipped hour (02:30 on the spring day) fires once, at 03:30
  local. A time that happens twice on the autumn night fires at the first one only. Spring's `ZonedDateTime`
  arithmetic, used before the audit, skipped the spring day and fired a daily 02:30 job twice in autumn. The cost of
  the rule: an hourly or every-minute cron pauses for the repeated hour in autumn (the second 02:00 to 02:59 is the
  same wall-clock time again).
- A skipped fire (job could not be created) leaves a row with `skipped_reason`, visible with a query. There is no API
  for it yet.
- Tests: `ScheduleIntegrationTest` (several threads polling together, one job per fire time; one-day downtime; DST;
  a claim without a job) and `CronScheduleTest`.
