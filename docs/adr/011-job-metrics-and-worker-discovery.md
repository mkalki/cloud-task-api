# ADR 011: Job metrics recorded where the work happens, global gauges from the scheduler, workers found by DNS

- **Status:** Accepted
- **Date:** 2026-12-28
- **Feature:** F7 observability (PRD FR-7.1 to FR-7.4)

## Context

The system runs as several JVMs: one `app` (api + scheduler) and N `worker` replicas. Before F7 only the app was
scraped and there were no job metrics. PRD FR-7.1 asks for counters and timers about attempts, gauges about the
queues and the dead-letter queue, and FR-7.2 asks Prometheus to find every worker replica.

Two kinds of number exist:

1. **Events a process saw:** an attempt finished, a retry was scheduled, a lease expired, a job was claimed late.
   Only the process that did it knows, so each process must count its own.
2. **State of the whole system:** queue lengths in Redis, DEAD rows in PostgreSQL, live worker heartbeats. Any process
   can read them and gets the same answer.

## Decision

- **Counters and histograms are recorded by the process that did the work** (`JobMetrics`): the worker for its
  attempts and schedule lag, the reaper for lease expirations and `WORKER_LOST`. They are recorded after the
  transaction commits. Grafana sums them over all targets.
- **Global gauges are registered only in the scheduler role** (`JobGauges`). If every worker exposed queue depth,
  `sum` would multiply it by the number of replicas. With several schedulers the dashboard uses `max`.
- **Gauges read lazily and cache for 5 s** (`CachedReading`). A failed read is cached too and reported as `NaN`, so
  the panel shows a gap instead of a stale number.
- **A scrape waits at most 1 s per reading** (`cloudtask.metrics.gauge-read-timeout`, added by the F7 audit). The read
  runs on the reading's own thread; if it is slower, the gauge reports `NaN` and the read finishes in the background,
  with no second read started until it does. Before this, PostgreSQL being down made `count(*)` wait 30 s for a
  Hikari connection inside the scrape, Prometheus timed the scrape out after 10 s, and every metric of the app
  (HTTP, JVM, pool) went missing at the moment it was needed.
- **Duration and lag are histograms with fixed buckets**, not client-side percentiles. Percentiles computed inside
  one JVM cannot be combined across workers; bucket counts can (`histogram_quantile` over `sum by (le)`).
- **Tags are bounded**: `type` is a registered handler type or `unknown`; `outcome` is the attempt-outcome enum;
  `queue` is one of three names. No ids.
- **Prometheus finds workers with `dns_sd_configs`** on the Compose service name `worker`. Docker's embedded DNS
  returns one A record per replica, re-resolved every 15 s.
- **MDC (`JobMdc`)** carries `jobId`, `workerId` and `attempt` on every thread that works on a job (poll loop, job
  thread, handler thread, lease timer) and per job in the promoter, reaper and reconciler.

## Alternatives considered

- **Pushgateway for workers:** made for short batch jobs; it keeps the last value of a dead worker forever. Pull with
  DNS discovery reports a dead worker as `up == 0`, which is what we want.
- **Static targets `worker-1:8081, worker-2:8081`:** breaks as soon as the replica count changes.
- **Gauges in every role and `max` in Grafana:** works, but N workers then all poll Redis and PostgreSQL for the
  same numbers. One role keeps the read load fixed.
- **A scheduled refresher thread for the gauges:** reads even when nobody scrapes. The lazy cache also runs its read
  on a thread (for the timeout), but only when a scrape asks for it.
- **JSON (structured) logs:** Boot 3.4+ supports them without a dependency, but they make `docker compose logs`
  harder to read for now. The MDC is in place, so switching later is one property.

## Consequences

- The PRD name `jobs_dead_total` is exposed as `jobs_dead`: the Prometheus Java client 1.x strips `_total` from
  gauges because the suffix is reserved for counters. A counter would be wrong, because the DEAD count goes down on
  admin retry and delete.
- Gauges disappear if no scheduler runs. That is acceptable: without a scheduler no job moves either, and
  `up{job="cloudtask"}` shows it.
- `workers_active` comes from heartbeats (up to 15 s stale). `count(up{job="cloudtask-worker"} == 1)` is shown next
  to it as an independent check.
- A scrape waits at most 3 s for the gauges (three readings, 1 s each), whatever state Redis and PostgreSQL are in.
- With one Prometheus scraping every 15 s the 5 s cache never hits; it only bounds the reads when several clients
  scrape. The read timeout, not the cache, is what protects the scrape during an outage.
- Three daemon threads (one per reading) exist in the scheduler role. They are stopped when the context closes.
