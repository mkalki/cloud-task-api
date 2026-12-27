# ADR 008: Dependency counter, not polling parents

- **Status:** Accepted
- **Date:** 2026-12-27
- **Feature:** F5 (PRD FR-5.3 to FR-5.7)

The F5 prompt calls this "ADR 006". Numbers 006 and 007 were already taken by F4, so it is 008.

## Context

A workflow job may run only after all of its parents have succeeded. Something must notice that the last parent
finished and make the child runnable. That check must be correct when two parents finish at the same moment on two
workers, when a completion is reported twice, and when the process dies between the database commit and Redis.

## Decision

Each job stores `pending_parents`, the number of parents that have not succeeded yet. A job with parents starts
`BLOCKED`; a job without parents starts `PENDING`.

When a job's fenced `SUCCEEDED` update matches its row, the same transaction:

1. decrements `pending_parents` of its `BLOCKED` children (`job_dependencies.depends_on_job_id = parent`), and
2. moves every child that reached 0 from `BLOCKED` to `PENDING` with `run_at = now`.

After the commit the new `PENDING` jobs are added to `jobs:scheduled`. A missed Redis call is repaired by the
reconciler, which already puts every `PENDING` row back. As a second safety net, the reconciler also releases any
`BLOCKED` row whose counter is 0 (a state the normal path never leaves behind).

Every transaction that changes the graph state of a workflow first takes a row lock on the workflow
(`SELECT ... FOR UPDATE` on `workflows`): a job succeeding or dying (worker, failure service, reaper), a workflow
cancel, an admin retry, and the reconciler's release of a `BLOCKED` job at 0. Submit writes the workflow row before
its job rows. The lock is always taken before any job row is changed, in every code path, so these transactions
cannot form a wait cycle. Claims, promotions, retries with backoff and lease renewals touch one job row, never wait
for the workflow lock, and so cannot close a cycle either. `WorkflowLockingIntegrationTest` holds the workflow lock,
starts each path, and proves the blocked path holds no job row.

The graph methods of `WorkflowProgress` are `Propagation.MANDATORY`: called without the caller's transaction they
throw instead of committing on their own. `enqueue` refuses to run inside a transaction, so Redis never sees a job
whose row could still roll back.

Failure: when a job becomes `DEAD`, in the same transaction, every `BLOCKED` descendant (recursive CTE over
`job_dependencies`) becomes `UPSTREAM_FAILED`. An admin retry of the dead job re-opens its `UPSTREAM_FAILED`
descendants to `BLOCKED` with a recomputed counter, but only those whose parents can all still succeed.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Counter on the child, decremented with the parent's success (chosen) | One indexed update per edge, at the moment it matters. No scan. The fenced success update makes it exactly once per parent | A counter can drift if a bug skips a decrement; the reconciler's BLOCKED-at-0 sweep and the derived workflow status make that visible |
| Poll: a timer looks for BLOCKED jobs whose parents are all SUCCEEDED | Simple, no counter to keep right | A join over all blocked jobs every few seconds, and a child waits up to one poll interval after its last parent. Load grows with the number of waiting jobs, not with the work done |
| Compute on success: count the child's unfinished parents with a query instead of storing a counter | No stored counter | Two parents finishing at once can each count the other as unfinished (READ COMMITTED), so nobody releases the child. Needs the same lock as the counter, and a query per child |
| Events (Redis pub/sub or a stream) per success | Fast fan-out | Redis is disposable (golden rule 1): a lost event would leave the child blocked forever unless a poller backs it up |

## Consequences

- **Exactly one decrement per parent.** Only the run whose fenced update returned 1 row decrements. A duplicate or
  late completion is fenced (0 rows, outcome `FENCED`) and changes no counter. Tested by
  `WorkflowExecutionIntegrationTest.aDuplicateCompletionOfAParentDoesNotDecrementItsChildTwice`.
- **Parallel parents.** Two parents finishing at the same time serialize on the workflow lock, so the second one sees
  the first one's decrement. The lock is held for a few small updates, and a workflow has at most 100 jobs.
- **A single job of a workflow cannot be cancelled or deleted on its own (409).** Its children would wait for a
  parent that never succeeds. Cancel the workflow instead.
- **Admin retry with several dead parents.** A job that also waits for another `DEAD` or `CANCELLED` parent stays
  `UPSTREAM_FAILED` until that parent is retried too.
- **The workflow status is derived** from its jobs (`RUNNING`, `SUCCEEDED`, `CANCELLED`, `FAILED`) and never stored, so
  it cannot disagree with them. `FAILED` is not final: an admin retry can make the workflow run again.
