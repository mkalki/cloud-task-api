# ADR 009: Redis Pub/Sub bridge for live job events, lossy by design

- **Status:** Accepted
- **Date:** 2026-12-27
- **Feature:** F6 (PRD section 6, F6)

The F6 prompt calls this "ADR 007". That number was already used by `007-full-jitter-backoff.md`, so it is 009.

## Context

The browser should see a job move PENDING → QUEUED → RUNNING → SUCCEEDED live. The status changes happen in three
roles (`api`, `scheduler`, `worker`) that run as different JVMs in production, so a Spring `ApplicationEvent` from a
worker never reaches the API that holds the browser's WebSocket. Constraints:

- PostgreSQL is the source of truth (AGENTS.md rule 1). A live view must never be the only record of anything.
- A job's success must never fail or wait because the event could not be delivered.
- A user must only ever see their own jobs (rule 8), and events must carry no payload or error text (PRD FR-6.4).
- No heavy new dependencies (rule 10). Redis is already running.

## Decision

Every status change calls `JobEventPublisher`, which publishes a small JSON event to the Redis Pub/Sub channel
`job-events` after the database commit. Each API instance subscribes (`RedisMessageListenerContainer`) and
`JobEventBridge` forwards each event to the owner's STOMP sessions only (`/user/queue/job-events`), and DEAD events
also to `/topic/admin/events`. Delivery is best effort: a lost event is never retried. The dashboard re-reads the job
list over REST every time it (re)connects, so a lost event costs a stale row until then, never wrong data.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Redis Pub/Sub, lossy, REST re-sync (chosen) | Already running; one command per event; no storage; simple to explain | Events are lost while an API instance is disconnected; every instance gets every event |
| Redis Streams with consumer groups | Durable, replayable, acknowledged | Needs trimming, consumer-group bookkeeping and pending-entry handling for a view that already re-syncs over REST |
| Transactional outbox table polled by the API | Exactly the committed changes, survives every crash | Extra table, polling lag and cleanup for data that is only a hint |
| Browser polls `GET /jobs` | No new moving parts | Load grows with open tabs; seconds of lag; not "live" |
| STOMP broker relay (RabbitMQ) | Scales routing across many API instances | A new piece of infrastructure (rule 10) |

## Consequences

- **After commit, never before.** Inside a transaction the publisher registers an `afterCommit` hook, so a rolled-back
  change is never announced. Outside one (the promoter's and the claim's single-statement updates are already
  committed) it sends at once. A crash between commit and publish loses the event; the REST re-read covers it.
- **Never throws.** A Redis or serialization failure is logged and dropped, so Redis trouble cannot fail a job.
- **Subscribe, then read.** The dashboard subscribes first and buffers events while `GET /jobs` runs, then applies them
  on top of the page, so the gap between "list read" and "subscribed" cannot hide a change.
- **Isolation lives in the interceptor.** `StompAuthInterceptor` checks the JWT on CONNECT and allows SUBSCRIBE to
  exactly two destinations; the user destination is mapped by the broker to the caller's own session. SEND is refused.
- **Duplicates and order.** Events can repeat (an `UPSTREAM_FAILED` descendant may be announced twice) and, across
  JVMs, arrive out of order. The dashboard just shows the latest event for a row; the next REST read is authoritative.
- **Scale limit.** Every API instance receives every event and drops those whose owner is not connected to it. That is
  fine for a handful of instances; beyond that, a broker relay or per-user channels would be needed.
- **Token expiry.** The JWT is checked on CONNECT only. ~~An open socket keeps receiving its owner's events after the
  token expires, until it closes.~~ Changed by ADR 010: the socket is closed with code 4001 when the token expires.
- **Sending.** ADR 010 moved the Redis send off the caller's thread, so a slow Redis cannot hold up a transition.
