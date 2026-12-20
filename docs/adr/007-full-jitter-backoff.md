# ADR 007: Full-jitter exponential backoff

- **Status:** Accepted
- **Date:** 2026-12-20
- **Feature:** F4 (PRD FR-4.1)

## Context

When a dependency fails (a webhook target is down, a database restarts) many jobs fail at about the same time. If every
one retries after the same delay, they all come back together and can knock the dependency over again.

## Decision

The wait after failed attempt `n` is a random value from 0 to `min(max-delay, base-delay * 2^(n-1))`, both ends included
(`RetryPolicy`). Defaults: base 2 s, cap 5 min (`cloudtask.jobs.retry.base-delay`, `max-delay`). The delay is computed from the attempt
that just failed, and `run_at = now + delay`. The random source is passed to the class, so tests fix it. The ceiling is
computed without overflow for any attempt number.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Full jitter (chosen) | Spreads retries over the whole window. Fewest competing calls in the AWS Architecture Blog comparison | A single retry can come almost at once (delay near 0) |
| Fixed delay | Simple | Synchronised retry storms |
| Exponential, no jitter | Predictable | Jobs that failed together retry together at every step |
| Equal jitter (half fixed, half random) | Never retries at once | Less spread than full jitter |

## Consequences

- A job can be retried immediately. That is intended: the retry still goes through jobs:scheduled and the promoter, and the job leaves jobs:processing first so the promoter does not drop it.
- Total time to DEAD varies run to run. Tests assert bounds, never exact values.
- `max-attempts` (1 to 10, set per job at submit) limits how often a job is retried. `PermanentJobFailure` skips the retries.
