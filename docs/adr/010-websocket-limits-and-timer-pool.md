# ADR 010: Limits on the open WebSocket handshake, a separate pool for job timers, and a non-blocking event sender

- **Status:** Accepted
- **Date:** 2026-12-28
- **Feature:** F6 hardening (extends ADR 009)

## Context

F6 (ADR 009) shipped a working real-time layer. A review of it found five gaps:

1. **The /ws handshake is open to anyone.** Browsers cannot send an `Authorization` header on a WebSocket handshake,
   so the JWT is checked on the STOMP CONNECT frame. Until then a socket costs memory and a thread slot, and nothing
   limited how many such sockets there were or how long they could stay silent.
2. **Tokens outlived themselves.** The JWT was checked once, on CONNECT. A socket opened with a token that expires in
   an hour kept receiving events for days.
3. **The timers shared a pool.** `@EnableWebSocketMessageBroker` creates a `messageBrokerTaskScheduler` bean. With it
   present, Boot's default scheduler backs off and Spring runs every `@Scheduled` method (promote, reap, reconcile)
   on the broker's pool. In a scheduler-only JVM, Boot's default pool has one thread, so a slow reconcile delays
   every promote.
4. **A slow Redis could hold up a job.** The publisher sent events in `afterCommit` on the caller's thread. With Redis
   down, each send waited for the 2 s command timeout, so a workflow step announcing 100 jobs could block a worker
   thread for minutes.
5. **The SUBSCRIBE allowlist was exact, but other commands were a denylist.** ACK, NACK, BEGIN, COMMIT and ABORT passed
   through, and the interceptor did not refuse a second CONNECT on a socket that was already authenticated.

## Decision

- **`WebSocketSessionGuard`** (API role) tracks every socket of its instance. It closes a socket that has not
  authenticated within `cloudtask.realtime.connect-timeout` (10 s, close code 1008), refuses a new socket at once when
  `max-pending-sessions` (100) already wait for CONNECT (1013), and closes an authenticated socket when its JWT `exp`
  passes, with close code **4001**. The dashboard treats 4001 as "ask for a new token", not "reconnect". The check runs
  every `session-check-interval` (5 s) on the broker's scheduler.
- **Transport limits** in `WebSocketConfig`: 8 KB per inbound frame, 256 KB send buffer and 10 s send time per client,
  origins limited to the page's own origin unless `allowed-origins` lists others. STOMP heart-beats (10 s) run on the
  broker scheduler, so a half-open connection is noticed.
- **`StompAuthInterceptor` is an allowlist of commands:** CONNECT/STOMP (token check, once per socket), SUBSCRIBE
  (exact match against two destinations), UNSUBSCRIBE (authenticated only), DISCONNECT and heart-beats. Everything else
  is refused with an ERROR frame, which also closes the socket.
- **`jobTimerScheduler`:** a 3-thread `ThreadPoolTaskScheduler` set through a `SchedulingConfigurer`, one thread per
  timer. The broker keeps its own pool.
- **The publisher only enqueues.** One background thread with a queue of 10,000 events does the Redis send. A full queue
  drops the event. After a failed send it drops events for 5 s instead of waiting for a timeout per event.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Guard with a periodic check (chosen) | One place, one rule per deadline, easy to test with a moved clock | A socket can live up to one check interval past its deadline |
| One scheduled close per socket at its deadline | Exact timing | One timer per socket to create and cancel; harder to test |
| Spring's `setTimeToFirstMessage` only | One line | Counts any frame (a heart-beat) as "first message"; checked lazily; no token expiry |
| Token in the handshake URL (`/ws?token=`) | Checked before the socket opens | Tokens end up in access logs, proxies and browser history |
| Re-validate the user on every event | Catches a deleted user at once | A database read per event per session |
| Keep the broker's pool for timers, make it bigger | No new bean | Heart-beats and job timers still compete; scheduler-only JVMs still get one thread |
| Synchronous send with a shorter Redis timeout | No new thread | Still blocks the caller during an outage, and a short timeout hurts every other Redis call |

## Consequences

- Correctness does not change: the guard and the sender only limit and speed up the real-time hint. Job state still
  changes only through fenced SQL (rules 1 and 3).
- An expired socket may live up to 5 s past `exp`; a silent socket up to 15 s (10 s timeout plus one check).
- The pending cap is approximate (two handshakes at the same instant can both pass) and per instance. It caps memory
  per instance, not per client IP; per-IP limits belong in a reverse proxy.
- Events queued in memory are lost if the JVM crashes. ADR 009 already accepts that: the dashboard re-reads over REST
  on connect and every 30 s.
- Under a long Redis outage, events are dropped instead of delivered late. A late status hint is of little use.
- Clients must answer heart-beats if they ask for them. The dashboard sends a newline every 10 s and closes the socket
  itself if it hears nothing for 30 s.
