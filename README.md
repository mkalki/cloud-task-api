# CloudTask

A Spring Boot REST API for per-user task management and a Redis-backed background job system with retries, a dead-letter queue, crash recovery and dependency workflows (DAGs). It focuses on secure access (JWT, roles, rate limiting, audit log), reliable at-least-once job execution, and Docker Compose deployment to EC2 through GitHub Actions, with Prometheus and Grafana for monitoring.

---

## Architecture & System Design

One image runs in three roles, chosen with Spring profiles. Compose starts `app` (`api,scheduler`) and `worker` (`worker`). With no profile set, the application runs as `api,scheduler`.

| Role | What it does |
|---|---|
| `api` | REST API: auth, tasks, jobs, workflows, admin endpoints |
| `scheduler` | Moves due jobs to the Redis ready queue, rebuilds Redis from PostgreSQL, reaps jobs of lost workers, fires recurring schedules |
| `worker` | Claims jobs from Redis, runs their handler, writes the result. Scales with `--scale worker=N` |

PostgreSQL is the source of truth. Redis holds queues that the reconciler can rebuild at any time, so a Redis wipe loses no jobs (ADR 002).

```mermaid
flowchart LR
    Client([Client]) -->|HTTP :8080| App["app<br/>api + scheduler"]
    App --> PG[(PostgreSQL<br/>Flyway migrations)]
    App --> Redis[(Redis<br/>job queues)]
    Worker["worker<br/>(0..N replicas)"] --> Redis
    Worker --> PG
    Prom[Prometheus :9090] -->|scrape /actuator/prometheus| App
    Prom -->|DNS discovery of every replica| Worker
    Graf[Grafana :3000] --> Prom
```

### Request lifecycle and authentication

```mermaid
flowchart LR
    R[Request] --> S[Request size limit]
    S --> J[JWT filter]
    J --> L[Rate limit<br/>per user]
    L --> A[Authorization<br/>USER / ADMIN]
    A --> C[Controller] --> Svc[Service] --> DB[(PostgreSQL)]
```

- `POST /api/v1/auth/login` returns a signed JWT access token (default 1 hour) and an opaque refresh token (default 7 days).
- Refresh tokens are 32 random bytes. Only their SHA-256 hash is stored. `/refresh` revokes the used token and issues a new pair. `/logout` revokes the token. A revoked or expired token returns `401`.
- Authentication is stateless: no session, CSRF disabled. `/api/v1/admin/**` requires `ROLE_ADMIN`. Registration always creates `USER`; set the admin role in the database.
- The size filter runs before authentication, so an oversized body gets `413` without a token check.

### Job lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING: submit
    [*] --> BLOCKED: workflow job with parents
    BLOCKED --> PENDING: last parent succeeded
    BLOCKED --> UPSTREAM_FAILED: an ancestor is DEAD
    UPSTREAM_FAILED --> BLOCKED: admin retry of the ancestor
    BLOCKED --> CANCELLED: workflow cancel
    PENDING --> QUEUED: promoter (run time reached)
    QUEUED --> RUNNING: worker claims
    RUNNING --> SUCCEEDED
    RUNNING --> PENDING: failure, attempts left (backoff)
    RUNNING --> DEAD: attempts used up, or permanent failure
    DEAD --> PENDING: admin retry
    PENDING --> CANCELLED: cancel
    QUEUED --> CANCELLED: cancel
    RUNNING --> CANCELLED: cancel
```

- **Queues.** `jobs:scheduled` (by run time), `jobs:ready` (priority 9 first, then first in first out), `jobs:processing` (by lease deadline). Moves between them are atomic Lua scripts.
- **Leases and fencing.** A claim holds the job for `lease-ms` and is renewed every third of it. Every result is written with `WHERE status = 'RUNNING' AND attempt = ? AND locked_by = ?`. A worker that lost its lease writes nothing; its attempt is recorded as `FENCED` (ADR 003).
- **Retries.** Failures and timeouts retry until `maxAttempts` (default 3) with full-jitter exponential backoff, then the job is `DEAD` (ADR 007). A permanent failure (for example HTTP 4xx from a webhook) or a missing handler is `DEAD` at once.
- **Dead-letter queue.** It is the `DEAD` status in PostgreSQL, not a separate structure (ADR 006). Admins list, retry and delete dead jobs.
- **Crash recovery.** The reaper (every 5 s) finds `RUNNING` rows with an expired lease, records a `WORKER_LOST` attempt, and applies the retry rule. It works even if Redis lost `jobs:processing`. A killed worker's job runs again after roughly lease (30 s) + reaper interval (5 s) + retry delay.
- **Delivery is at-least-once.** A job can run twice after a crash, so handlers must be idempotent.
- **Graceful shutdown.** On SIGTERM a worker stops claiming and waits up to `shutdown-grace` (30 s) for running jobs. Anything still running stays `RUNNING` until its lease expires.
- **Heartbeat.** Workers write a `worker:{id}:hb` key every 5 s (15 s TTL). It is for the admin worker list only and never triggers recovery (ADR 005).
- **Redis outage.** Submitting a job or workflow still succeeds and the reconciler enqueues it later. `/actuator/health` reports `db` and `redis` separately and returns `503` while Redis is down, but `/api/v1/tasks` keeps working.

### Workflows (DAGs)

A workflow is a set of jobs plus dependencies `{from, to}`: `to` runs only after `from` has succeeded. Jobs whose parents are done run in parallel on any worker.

```mermaid
flowchart LR
    A[a] --> B[b]
    A --> C[c]
    B --> D[d]
    C --> D
```

- **Validation.** Kahn's algorithm rejects a cycle with `422` and names the keys on it (`Workflow has a cycle: x -> y -> x`). Unknown keys, self-dependencies, duplicate keys or edges, more than 100 jobs or 500 dependencies, and any job the single-job rules reject give `400`. Nothing is stored unless everything is valid.
- **Submit.** The workflow, its jobs and its edges are written in one transaction. Jobs without parents are `PENDING`; the others are `BLOCKED` with `pending_parents` = their number of parents.
- **Release.** In the same transaction as a job's fenced `SUCCEEDED` update, each child's counter goes down by one and children at 0 become `PENDING`. They are enqueued after the commit; if that is lost, the reconciler adds them. Only the run whose fenced update matched does this, so a duplicate completion cannot decrement twice (ADR 008).
- **Failure.** When a job becomes `DEAD`, all its `BLOCKED` descendants become `UPSTREAM_FAILED` in the same transaction. Other branches keep running. An admin retry of the dead job re-opens its descendants with a recomputed counter, unless they also wait for another dead or cancelled parent.
- **Locking.** A success, a death, a cancel, an admin retry and the reconciler's release each take a row lock on the workflow before any job row, so they run one at a time per workflow and cannot deadlock.
- **Cancel.** `POST /workflows/{id}/cancel` cancels every unfinished job. Running ones stop at their next lease renewal. A single job of a workflow cannot be cancelled or deleted on its own (`409`).
- **Status** is derived from the jobs: `RUNNING` while any job can still run, then `SUCCEEDED`, `CANCELLED` or `FAILED`.

### Live dashboard (WebSocket)

Open `http://localhost:8080/dashboard.html`, paste an access token from `POST /api/v1/auth/login` and press Connect.

```mermaid
flowchart LR
    W[worker / scheduler / api] -- "status change committed" --> P[JobEventPublisher]
    P -- "PUBLISH job-events" --> R[(Redis Pub/Sub)]
    R --> B1[JobEventBridge on API 1]
    R --> B2[JobEventBridge on API 2]
    B1 -- "/user/queue/job-events (owner only)" --> U[Browser]
    B1 -- "/topic/admin/events (DEAD, admins only)" --> A[Admin browser]
```

- **Event:** `{jobId, workflowId?, ownerId, type, status, attempt, ts}`. No payload, no error text.
- **After commit only:** a change that rolls back is never announced. A Redis failure is logged and dropped; it never fails a job.
- **Auth:** STOMP endpoint `/ws`. The JWT goes in the CONNECT frame's `Authorization: Bearer ...` header and is checked with the same `JwtService` as REST. SUBSCRIBE is allowed to `/user/queue/job-events` (your own events) and, for `ROLE_ADMIN`, `/topic/admin/events`. Everything else, and every SEND, is refused.
- **Lossy by design:** Pub/Sub keeps nothing. The dashboard re-reads `GET /api/v1/jobs` every time it connects or reconnects, and every 30 s, and buffers live events during that read (ADR 009). Admins also see queue depths and live workers, read over REST on connect and on Refresh.
- **Never in a job's way:** events are sent by one background thread with a bounded queue. A full queue drops the event; after a Redis failure, events are dropped for 5 s instead of each waiting for a timeout.
- **Open handshake, tight limits (ADR 010):** a socket that has not sent a valid CONNECT within 10 s is closed, at most 100 unauthenticated sockets per instance, one CONNECT per socket, 8 KB per client frame, same-origin handshakes only by default. A socket is closed with code `4001` when its token expires; the dashboard then asks for a new token. Only CONNECT, SUBSCRIBE, UNSUBSCRIBE and DISCONNECT are accepted from clients.
- **Several API instances:** each instance forwards an event only to its own sessions of that owner, so every open tab gets it once.
- **Token handling in the page:** the token stays in page memory (not in a URL or browser storage), server data is rendered with `textContent` only, and reconnects use jittered exponential backoff (up to 30 s).

| Setting (`cloudtask.realtime.*`) | Default | Meaning |
|---|---|---|
| `allowed-origins` | empty | Extra origins allowed to open `/ws`; empty = the page's own origin only |
| `connect-timeout` | `10s` | Close a socket that has not authenticated by then |
| `max-pending-sessions` | `100` | Most unauthenticated sockets per API instance |
| `session-check-interval` | `5s` | How often deadlines and token expiry are checked |
| `heartbeat` | `10s` | STOMP heart-beat the broker offers both ways |
| `max-message-bytes` | `8192` | Largest frame a client may send |
| `send-buffer-bytes` | `262144` | Buffered bytes per slow client before its socket is closed |
| `send-time-limit` | `10s` | Longest single send to one client |

### Recurring jobs (cron)

`POST /api/v1/schedules` stores a job template (`type`, `payload`, `priority`) with a cron expression and an IANA time zone. Each time the cron fires, the scheduler role submits a normal job for the schedule's owner. `GET /api/v1/schedules` lists your schedules and `DELETE /api/v1/schedules/{id}` removes one (jobs it already created keep running).

```bash
curl -X POST http://localhost:8080/api/v1/schedules -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"type":"demo.work","payload":{"durationMs":500},"cron":"0 0 9 * * MON-FRI","timezone":"Europe/Berlin"}'
```

- **Cron format.** Spring's `CronExpression`: six fields, `second minute hour day-of-month month day-of-week`. A five-field cron is rejected with `400`. The time zone must be an IANA region id (`Europe/Berlin`, `UTC`), default `UTC`; an offset such as `+02:00` is rejected. The type and payload are checked at create time with the same rules as `POST /jobs`.
- **Limits.** At most 20 schedules per user (`429`), and a schedule may not fire more often than once a minute (`400`).
- **No leader.** Every scheduler instance polls the due schedules. For one fire, one transaction inserts `schedule_fires (schedule_id, fire_time)` (unique) and moves `next_fire_at` forward. Only the instance whose insert succeeds submits the job, so two schedulers produce one job per fire time (ADR 012).
- **Missed runs.** After downtime only the latest missed fire time creates a job, and the next fire is the first one after now. One day of downtime on an every-minute schedule gives one job, not 1440.
- **Daylight saving.** The cron is matched against the wall-clock time of the schedule's time zone, and each matching wall-clock time fires once. "09:00 Europe/Berlin" is 08:00Z before the spring change and 07:00Z after it. 02:30 on the spring day (a time that does not exist) fires at 03:30; 02:30 on the autumn night (a time that happens twice) fires at the first one only. An hourly or every-minute cron pauses for the repeated autumn hour.
- **Crash between claim and job.** A fire row with no job is completed by a later poll (after 30 s). The job's Idempotency-Key is `schedule:<scheduleId>:<fireTimeMillis>`, so it is never created twice. If the job still cannot be created after 10 min, the fire is marked skipped.
- **Owner checks at fire time.** Every fire goes through the same validation as `POST /jobs`, with the owner's role as it is at that moment. A `maintenance.cleanup` schedule with scope `GLOBAL` whose owner is no longer an admin is skipped. A fire at the owner's active-job limit is skipped, not retried.
- **Deleting a schedule** while a fire is being created can still let that one job through. The fire record is deleted with the schedule, the job stays.
- **Scheduled jobs are not audited** (there is no request, user or IP address to record). Creating and deleting a schedule is audited. If a fire cannot create its job (the owner is at the active-job limit, or the type was removed), the fire is recorded with `skipped_reason` and logged.

| Setting (`cloudtask.schedules.*`) | Default | Meaning |
|---|---|---|
| `max-per-user` | `20` | Most schedules per user |
| `min-interval` | `PT1M` | Shortest allowed gap between fires |
| `batch-size` | `100` | Due schedules handled per poll |
| `repair-after` | `PT30S` | Age of a fire without a job before a poll creates the job |
| `repair-window` | `PT10M` | How long a poll keeps trying to create that job |

The `@Scheduled` timers (promote, reap, reconcile, schedule fires) run on their own 4-thread pool (`jobTimerScheduler`), apart from the WebSocket broker's scheduler, so neither can hold up the other.

Design decisions are recorded in [`docs/adr/`](docs/adr/).

---

## Tech Stack

| Area | Technology | Version | Used for |
|---|---|---|---|
| Language | Java | 21 | Application code (Amazon Corretto in CI, Eclipse Temurin in the image) |
| Framework | Spring Boot (Web, Validation, Security, Data JPA, Data Redis, WebSocket, Actuator) | 3.5.16 | REST API, STOMP over WebSocket, roles `api` / `scheduler` / `worker` |
| Persistence | PostgreSQL + Hibernate | 18 | Source of truth for users, tasks, jobs, attempts, workflows, schedules, audit log |
| Migrations | Flyway | managed by Spring Boot | Versioned schema (`V2` to `V15` and a `B1` baseline); Hibernate only validates |
| Queue and cache | Redis (Lettuce client) | 7 (`redis:7-alpine`) | Scheduled and ready queues, leases, Lua scripts, heartbeats, Pub/Sub events. Disposable: rebuilt from PostgreSQL |
| Authentication | Spring Security, jjwt, BCrypt | jjwt 0.13.0 | JWT access tokens, hashed rotating refresh tokens, `USER` / `ADMIN` roles |
| Rate limiting | Bucket4j | 8.19.0 | Per-user token bucket (default 100 requests per minute) |
| Outbound HTTP | Apache HttpClient 5 | managed by Spring Boot | SSRF-safe `http.webhook` handler |
| API docs | springdoc OpenAPI | 2.8.13 | Swagger UI at `/swagger-ui` |
| Observability | Micrometer, Prometheus, Grafana | images untagged (latest) | Job metrics, scraped from the app and every worker; provisioned dashboard |
| Containers | Docker (multi-stage build), Docker Compose | Compose 2.24.4+ for `compose.prod.yaml` | One image for every role; `compose.prod.yaml` for the server |
| Reverse proxy | Nginx + Let's Encrypt (certbot) | host package | HTTPS for cloudtask.dev, `/ws` upgrade, forwarded headers |
| Cloud | AWS EC2 | t3.medium assumed | Single host running the whole stack |
| CI/CD | GitHub Actions | | CI: build and test. CD: deploy over SSH, then health, worker and heartbeat checks |
| Testing | JUnit 5, Mockito, Spring Boot Test, Testcontainers, Awaitility | managed by Spring Boot | Unit tests and integration tests against real PostgreSQL and Redis |

---

## Key Features

- **Authentication & RBAC:** Stateless JWT access tokens, rotating refresh tokens with logout revocation, `USER` and `ADMIN` roles. Users can access only their own tasks and jobs. Another user's job returns `404`.
- **Task management:** Create, read, update and soft-delete tasks, with pagination, sorting, filters (status, priority, title, due date range) and keyword search.
- **Background jobs:** Submit jobs with priority, delay or `runAt`, retry limit, timeout and an optional `Idempotency-Key`. Each user is limited to 1000 active jobs.
- **Workflows:** Submit up to 100 jobs with dependencies. They run in dependency order with parallel branches; a dead job fails its descendants, and an admin retry re-opens them.
- **Recurring jobs:** Cron schedules with an IANA time zone. Several scheduler instances create exactly one job per fire time, and downtime produces one catch-up job instead of a flood.
- **Live dashboard:** `dashboard.html` shows your jobs changing status in real time over STOMP/WebSocket, fed through Redis Pub/Sub from every role. Each user receives only their own events; admins also see dead jobs, queue depths and workers.
- **Reliable execution:** Priority and delayed queues, leases with fencing, retries with full-jitter backoff, a dead-letter queue with admin retry and delete, and automatic recovery of jobs from crashed workers.
- **Safe handlers:** Job types are an allowlist. `http.webhook` blocks private, loopback and link-local addresses (including cloud metadata), re-checks every redirect, and resolves DNS only to validated addresses. Payloads are validated at submit and again at run time.
- **Traffic control & auditing:** Token-bucket rate limiting per user (default 100 requests per minute, returns `429` with `Retry-After`; auth and actuator paths are excluded), request limits of 72 KB on `POST /api/v1/jobs` and `POST /api/v1/schedules` and 1 MB on `POST /api/v1/workflows`, and audit log rows with user, IP address and User-Agent for registration, login, logout, token refresh, task changes, job and workflow submit and cancel, and admin actions.
- **Versioned schema migrations:** Flyway applies migrations at startup. Hibernate only validates the schema (`ddl-auto=validate`). The `app` service owns migrations; `worker` has Flyway disabled.
- **Observability:** Actuator health (database and Redis); Prometheus metrics for queue depths, throughput by outcome, retries, attempt duration, schedule lag, lease expirations, live workers and the DEAD count, scraped from the app and every worker replica; a provisioned Grafana jobs dashboard; log lines tagged with `jobId`, `workerId` and `attempt`.
- **Chaos and load tests:** Scripts kill workers and the scheduler, restart and flush Redis, pause PostgreSQL and race 50 duplicate submits, then check that no job was lost or completed twice. A load harness measures throughput and latency (see Performance).

---

## Getting Started

### Prerequisites

- Docker and Docker Compose v2
- JDK 21 (only for builds and runs outside Docker; the Maven wrapper is included)
- To run the tests, a running Docker daemon (Testcontainers)

### Environment Variables

The repository has no `.env.example`. Create a `.env` file in the project root (it is git-ignored). Compose reads these values:

```env
POSTGRES_DB=cloudtask
POSTGRES_USER=cloudtask
POSTGRES_PASSWORD=<your-database-password>
JWT_SECRET=<long-random-secret>
GRAFANA_ADMIN_PASSWORD=<grafana-admin-password>
```

| Variable | Used by | Default | Meaning |
|---|---|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | `postgres` service | none | Database created on first start. Compose passes the user and password to the app as `DB_USERNAME` and `DB_PASSWORD` |
| `DB_USERNAME`, `DB_PASSWORD` | application | none | Database credentials |
| `SPRING_DATASOURCE_URL` | application | `jdbc:postgresql://localhost:5432/cloudtask` | Set to `jdbc:postgresql://postgres:5432/cloudtask` by Compose |
| `JWT_SECRET` | application | none | Key used to sign access tokens |
| `REDIS_HOST`, `REDIS_PORT` | application | `localhost`, `6379` | Compose sets `redis`, `6379` |
| `SPRING_PROFILES_ACTIVE` | application | `api,scheduler` | Roles to run. Setting it replaces the default, so list every role |
| `GRAFANA_ADMIN_PASSWORD` | `grafana` service | `admin` | Grafana `admin` password. Applied when the Grafana container is created. Always set it on a server |

Main application settings (`application.properties`):

| Property | Default | Meaning |
|---|---|---|
| `jwt.expiration`, `jwt.refresh-expiration` | `3600000`, `604800000` (ms) | Access and refresh token lifetime |
| `rate-limit.capacity`, `.refill-tokens`, `.refill-duration-minutes` | `100`, `100`, `1` | Per-user token bucket |
| `cloudtask.jobs.max-active-per-user` | `1000` | Most `BLOCKED`, `PENDING`, `QUEUED` or `RUNNING` jobs per user |
| `cloudtask.jobs.max-payload-bytes` | `65536` | Largest job payload |
| `cloudtask.jobs.max-schedule-ahead-days` | `365` | Furthest a job can be scheduled |
| `cloudtask.jobs.retry.base-delay`, `.max-delay` | `2s`, `5m` | Backoff: wait after attempt `n` is random in `[0, min(max, base * 2^(n-1))]` |
| `cloudtask.scheduler.poll-interval` | `PT1S` | Promote loop |
| `cloudtask.scheduler.reconcile-interval` | `PT60S` | Rebuild Redis queues from PostgreSQL (also at startup) |
| `cloudtask.scheduler.reaper-interval` | `PT5S` | Recover jobs with expired leases |
| `cloudtask.scheduler.promote-batch-size`, `.reconcile-batch-size`, `.reap-batch-size` | `100`, `500`, `100` | Batch sizes |
| `cloudtask.schedules.*` | see Recurring jobs | Schedule cap, minimum interval, repair timings |
| `cloudtask.worker.concurrency` | `4` | Jobs one worker runs at once |
| `cloudtask.worker.lease-ms` | `30000` | Lease length, renewed every third of it |
| `cloudtask.worker.poll-min-ms`, `.poll-max-ms` | `200`, `1000` | Poll backoff when the queue is empty |
| `cloudtask.worker.shutdown-grace` | `30s` | Wait for running jobs on shutdown. Keep `spring.lifecycle.timeout-per-shutdown-phase` (45 s) above it and the container `stop_grace_period` (60 s) above both |
| `cloudtask.worker.heartbeat-interval`, `.heartbeat-ttl` | `5s`, `15s` | Worker heartbeat key |
| `cloudtask.webhook.connect-timeout-ms`, `.read-timeout-ms`, `.total-timeout-ms` | `5000`, `10000`, `30000` | Webhook timeouts |
| `cloudtask.webhook.max-response-bytes`, `.max-redirects` | `1048576`, `3` | Webhook response and redirect limits |
| `cloudtask.webhook.allow-loopback` | `false` | Tests only. Never enable in production |
| `cloudtask.request-size.rules[n].method` / `.path` / `.max-size` | `POST` `/api/v1/jobs` `72KB`, `POST` `/api/v1/workflows` `1MB`, `POST` `/api/v1/schedules` `72KB` | Request body limit per path. Setting any rule replaces the default list |

### Local Deployment (Docker Compose)

1. Clone the repository:

   ```bash
   git clone https://github.com/mkalki/cloud-task-api.git
   cd cloud-task-api
   ```

2. Start PostgreSQL, Redis, the app, one worker, Prometheus and Grafana:

   ```bash
   docker compose up -d --build
   ```

3. Check health (the response lists `db` and `redis`):

   ```bash
   curl -i http://localhost:8081/actuator/health
   ```

Useful commands:

```bash
docker compose up -d --build --scale worker=2   # run two workers
docker compose stop worker                      # graceful: waits for running jobs
docker compose kill worker                      # simulate a crash: jobs recover after the lease expires
docker compose -f compose.yaml -f compose.dev.yaml up -d   # also publish Redis on 127.0.0.1:6379 (local debugging only)
docker compose down -v                          # stop and DELETE the PostgreSQL and Redis volumes
```

| Service | Port | Notes |
|---|---|---|
| `app` | 8080 (API), 8081 (Actuator, `127.0.0.1` only) | `api,scheduler`. Heap `-Xmx384m`, memory limit 640 MB |
| `worker` | none published | `worker`. Health and metrics on container port 8081 (scraped by Prometheus). Heap `-Xmx256m`, memory limit 448 MB |
| `postgres` | 5432 | Published on `127.0.0.1` only |
| `redis` | none published | AOF persistence, `redis_data` volume |
| `prometheus` | 127.0.0.1:9090 | Config from `prometheus.yml`. No login, so loopback only |
| `grafana` | 127.0.0.1:3000 | Prometheus data source and the CloudTask Jobs dashboard are provisioned. Login `admin` / `GRAFANA_ADMIN_PASSWORD`. See Observability & Monitoring |

These are the local ports. On the server, `compose.prod.yaml` removes the PostgreSQL and Prometheus ports (see Production profile). Open Grafana through an SSH tunnel instead of a public port: `ssh -L 3000:127.0.0.1:3000 ec2-user@<host>`, then browse to http://localhost:3000. The CD workflow restarts both containers on every deploy, because they read `prometheus.yml` and the provisioning files only when they start.

To run outside Docker, start PostgreSQL and Redis, export `DB_USERNAME`, `DB_PASSWORD` and `JWT_SECRET`, then run `./mvnw spring-boot:run`. To run a worker on the same host, use a separate port: `SPRING_PROFILES_ACTIVE=worker SERVER_PORT=8081 java -jar target/cloud-task-api-0.0.1-SNAPSHOT.jar`.

---

## API Reference

Swagger UI: http://localhost:8080/swagger-ui/index.html. All paths are under `/api/v1`. Protected endpoints need `Authorization: Bearer <access token>`.

| Method | Endpoint | Description | Auth |
|---|---|---|---|
| POST | `/auth/register` | Register a user (`201`) | No |
| POST | `/auth/login` | Returns access and refresh tokens | No |
| POST | `/auth/refresh` | Rotates the refresh token, returns a new pair | No (refresh token in body) |
| POST | `/auth/logout` | Revokes the refresh token (`204`) | No (refresh token in body) |
| GET | `/tasks` | Your tasks, paged. Params: `page`, `size`, `sort`, `status`, `priority`, `title`, `dueAt`, `dueBefore`, `dueAfter`, `search` | Bearer |
| POST | `/tasks` | Create a task (`201`) | Bearer |
| GET | `/tasks/{id}` | Get a task | Bearer |
| PUT | `/tasks/{id}` | Update a task | Bearer |
| DELETE | `/tasks/{id}` | Soft-delete a task (`204`) | Bearer |
| POST | `/jobs` | Submit a job (`201`). A repeated `Idempotency-Key` returns the original job with `200` | Bearer |
| GET | `/jobs` | Your jobs without payloads. Params: `page`, `size` (1 to 100), `sort`, `status`, `type` | Bearer |
| GET | `/jobs/{id}` | One job with its attempts | Bearer |
| POST | `/jobs/{id}/cancel` | Cancel an unfinished job. `409` if already finished or part of a workflow | Bearer |
| POST | `/workflows` | Submit a workflow (`201`). `422` on a cycle | Bearer |
| GET | `/workflows/{id}` | Derived status, every job with its status and `pendingParents`, and the dependencies | Bearer |
| POST | `/workflows/{id}/cancel` | Cancel every unfinished job. `409` if the workflow already succeeded or failed | Bearer |
| GET | `/admin/workers` | Live workers from heartbeats | ADMIN |
| GET | `/admin/jobs` | Jobs of all users by `status` (default `DEAD`), paged, no payloads | ADMIN |
| POST | `/admin/jobs/{id}/retry` | `DEAD` to `PENDING`, attempt counter reset. `409` if not `DEAD` | ADMIN |
| DELETE | `/admin/jobs/{id}` | Delete a `DEAD` job and its attempts (`204`). `409` for a workflow job | ADMIN |
| GET | `/admin/queues` | Sizes of `jobs:scheduled`, `jobs:ready`, `jobs:processing` | ADMIN |
| GET | `/actuator/health` | Health of app, database and Redis (management port 8081) | No |
| GET | `/actuator/prometheus` | Prometheus metrics (management port 8081) | No |

Actuator runs on management port 8081, which Compose publishes on `127.0.0.1` only. Port 8080 serves the API, and `/actuator/*` is not available there. The health and Prometheus endpoints need no token, so keep 8081 off public interfaces.

Submit a job (only `type` is required; use `runAt` or `delaySeconds`, not both):

```json
{
  "type": "demo.work",
  "payload": { "durationMs": 500 },
  "priority": 5,
  "delaySeconds": 60,
  "maxAttempts": 3,
  "timeoutSeconds": 300
}
```

| Field | Rule |
|---|---|
| `priority` | 0 to 9, default 5. Higher runs first |
| `maxAttempts` | 1 to 10, default 3 |
| `timeoutSeconds` | 1 to 3600, default 300 |
| `runAt` | ISO-8601 UTC, at most 365 days ahead |

| Status | Meaning |
|---|---|
| `400` | Unknown type, field out of range, or payload the handler rejects |
| `401` | Missing or invalid token |
| `403` | Not allowed, for example `maintenance.cleanup` with `scope: GLOBAL` without `ADMIN` |
| `413` | Payload over 64 KB or body over 72 KB |
| `429` | Rate limit reached or active-job limit reached |

Job statuses: `BLOCKED` and `UPSTREAM_FAILED` (workflow jobs only), `PENDING`, `QUEUED`, `RUNNING`, `SUCCEEDED`, `DEAD`, `CANCELLED`. Attempt outcomes: `SUCCEEDED`, `FAILED`, `TIMEOUT`, `WORKER_LOST`, `FENCED`.

Submit a workflow. Each job takes the job fields above except `runAt` and `delaySeconds`, plus a `key` (letters, digits, `.`, `_`, `-`, at most 64):

```json
{
  "name": "diamond",
  "jobs": [
    { "key": "a", "type": "demo.work", "payload": { "durationMs": 500 } },
    { "key": "b", "type": "demo.work" },
    { "key": "c", "type": "demo.work" },
    { "key": "d", "type": "demo.work", "priority": 9 }
  ],
  "dependencies": [
    { "from": "a", "to": "b" }, { "from": "a", "to": "c" },
    { "from": "b", "to": "d" }, { "from": "c", "to": "d" }
  ]
}
```

A workflow counts all its jobs against the active-job limit at submit. [`docs/demo/workflow-diamond.sh`](docs/demo/workflow-diamond.sh) runs a diamond of the four real handlers on the Compose stack and polls it until it finishes.

Job handlers (`type`):

| Type | Does | Payload |
|---|---|---|
| `demo.work` | Sleeps, optionally fails at random | `durationMs` (0 to 60000), `failProbability` (0 to 1), `counterKey` (tests) |
| `http.webhook` | Calls a URL as the job owner | `url`, `method`, `headers` (allowlist, max 10), `body` |
| `tasks.daily-digest` | Counts the owner's tasks per status and overdue tasks, passes them to an `EmailSender` | none |
| `maintenance.cleanup` | Hard-deletes the owner's tasks soft-deleted more than N days ago, and old attempts of finished jobs | `olderThanDays` (1 to 3650, default 30), `scope` (`OWNER`, or `GLOBAL` for admins) |

`http.webhook` results: `2xx` succeeds. `408`, `429`, `5xx` and network errors are retried. Other statuses and refused requests are permanent (`DEAD` after one attempt). The URL, headers and body are never logged. `tasks.daily-digest` uses `LoggingEmailSender`, which sends no email.

---

## CI/CD & Production Deployment

1. **Continuous Integration** (`.github/workflows/ci.yml`): on every push and pull request to `main`, GitHub Actions sets up JDK 21 (Corretto) and a PostgreSQL 18 service, then runs `./mvnw clean package`. This runs the full test suite (Testcontainers starts its own PostgreSQL and Redis) and builds the JAR. CI does not build or publish a Docker image.
2. **Continuous Deployment** (`.github/workflows/cd.yml`): when CI succeeds for a push to `main`, the workflow connects to EC2 over SSH and:
   - runs `git fetch` and `git reset --hard origin/main` in the checkout on the instance;
   - sets `COMPOSE_FILE=compose.yaml:compose.prod.yaml`, so every Compose command uses the production profile, and checks the files with `docker compose config`;
   - prunes unused Docker data (not volumes), pulls base images and builds the `app` image on the instance, with retries;
   - starts the stack with `docker compose up -d --no-build --remove-orphans` (`WORKER_REPLICAS` workers, default 2);
   - waits until `GET http://localhost:8081/actuator/health` is `UP` **and** its `db` and `redis` components are `UP`;
   - waits until every worker container is healthy;
   - logs in as a dedicated admin account and waits until `GET /api/v1/admin/workers` lists at least one worker heartbeat (a healthy container only shows that the JVM is up; the heartbeat shows that the worker loop reaches Redis);
   - if the repository variable `RUN_SMOKE` is `true`, runs `scripts/smoke/e2e.sh` on the host;
   - on any failure prints `docker compose ps -a` and the last 200 log lines of `app`, `worker`, `postgres` and `redis`. A second step (`if: failure()`) collects all container logs, disk and memory use, for failures the script itself did not catch.

Images are built on the instance. No container registry or image tagging is used.

**GitHub secrets and variables used by CD:**

| Name | Kind | Meaning |
|---|---|---|
| `EC2_HOST`, `EC2_SSH_KEY` | secret | SSH target and private key. Set `EC2_HOST` to `cloudtask.dev` (or the instance's public IPv4), never the private `172.31.x.x` address: GitHub's runners cannot reach it, and the deploy fails with `dial tcp ***:22: i/o timeout` |
| `CD_ADMIN_USERNAME`, `CD_ADMIN_PASSWORD` | secret | An `ADMIN` account used only by the deploy check. Credentials, not a token: access tokens expire after one hour |
| `RUN_SMOKE` | variable | `true` runs the end-to-end smoke test after every deploy (creates one `smoke-*` user per run) |

Create the CD admin once on the host (pick your own name and a long random password):

```bash
curl -sS -X POST localhost:8080/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"username": "cd-health", "password": "<long-random-password>"}'
# Replace <POSTGRES_USER> and <POSTGRES_DB> with the values in .env
docker compose exec postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB> \
  -c "update users set role = 'ADMIN' where username = 'cd-health'"
```

Then store the name and password as the `CD_ADMIN_USERNAME` and `CD_ADMIN_PASSWORD` secrets. For manual Compose commands on the host, run `export COMPOSE_FILE=compose.yaml:compose.prod.yaml` first, so they act on the same services as the deploy.

### Production profile (`compose.prod.yaml`)

Sized for **one t3.medium (2 vCPU, 4 GiB)**. The container memory limits add up to 2,400 MiB, which leaves about 1.6 GiB for the OS, Docker and the PostgreSQL page cache.

| Service | Memory limit | JVM heap | Published | Other |
|---|---|---|---|---|
| `app` (`api,scheduler`) | 640 MiB | `-Xmx384m` | `127.0.0.1:8080` (behind Nginx), `127.0.0.1:8081` | SQL logging off, `-XX:+ExitOnOutOfMemoryError` |
| `worker` x `WORKER_REPLICAS` (2) | 448 MiB each | `-Xmx256m` | none | same flags |
| `postgres` | 384 MiB | | none (use `docker compose exec postgres psql`) | `shared_buffers=96MB`, `max_connections=60` |
| `redis` | 128 MiB | | none | `maxmemory 64mb`, `noeviction` |
| `prometheus` | 192 MiB | | none (Grafana reads it over the Compose network) | 7 days or 1 GB retention |
| `grafana` | 192 MiB | | `127.0.0.1:3000` | `GRAFANA_ADMIN_PASSWORD` is required, sign-up and anonymous access off |

Every service restarts unless stopped, and Docker keeps at most 3 x 10 MB of logs per container. Redis uses `noeviction` so that a full Redis refuses writes loudly instead of silently dropping queue entries.

A t3.small (2 GiB) does not fit this profile: even with one worker the limits add up to 1,952 MiB. Lower `WORKER_REPLICAS` in `.env` only on an instance with room to spare.

**Security group:** inbound `80/tcp`, `443/tcp` (Nginx) and `22/tcp` from anywhere (`0.0.0.0/0`). Nothing else; port 8080 is reached only by Nginx on the host. Port 22 stays open to all because GitHub-hosted runners connect from changing IP addresses; limiting it to your own IP blocks every deploy. SSH accepts key login only. To restrict it later, use a self-hosted runner or open 22 for the runner's IP at the start of each deploy. Grafana is reached through an SSH tunnel: `ssh -L 3000:127.0.0.1:3000 ec2-user@<host>`, then http://localhost:3000. Prometheus has no published port at all on the server; query it with `docker compose exec prometheus wget -qO- 'http://localhost:9090/api/v1/targets'`, or through Grafana's Explore view.

**Checks after a deploy:**

```bash
bash scripts/smoke/e2e.sh https://cloudtask.dev   # register, diamond workflow, SUCCEEDED, one attempt per job, order
bash scripts/smoke/port-scan.sh cloudtask.dev     # from your machine: only 22, 80 and 443 open
ssh ec2-user@<host> sudo ss -tlnp               # on the host: everything except 22, 80 and 443 on 127.0.0.1 or absent
```

**HTTPS:** the public API is https://cloudtask.dev, served by Nginx, which forwards to the app on port 8080. The app runs with `server.forward-headers-strategy=native`, so Tomcat takes the client IP and the `https` scheme from `X-Forwarded-For` and `X-Forwarded-Proto`, but only from a private or loopback address. Nginx runs on the host under systemd and is set up by hand; the reference site file is `deploy/nginx/cloudtask.dev.conf` (forwarded headers, the `/ws` upgrade, HSTS, 1 MB body limit). In production the app listens on `127.0.0.1:8080` only, so Nginx cannot be bypassed. The certificate is renewed by `certbot-renew.timer`; check it with `systemctl list-timers | grep certbot`.

---

## Observability & Monitoring

- **Actuator:** `/actuator/health` (components `db` and `redis`) and `/actuator/prometheus` are the exposed endpoints, on management port 8081 in every role.
- **Prometheus** (http://localhost:9090) scrapes every 15 s. Job `cloudtask` is `app:8081`. Job `cloudtask-worker` uses `dns_sd_configs` on the Compose service name `worker`: Docker's DNS returns one address per replica, so `docker compose up -d --scale worker=3` shows three `cloudtask-worker` targets under Status > Targets without editing `prometheus.yml`.
- **Grafana** (http://localhost:3000) is provisioned from `grafana/provisioning/`: a Prometheus data source (uid `prometheus`) and the **CloudTask Jobs** dashboard (`grafana/dashboards/cloudtask-jobs-dashboard.json`, folder CloudTask). The v1 dashboard (`grafana/dashboards/cloudtask-dashboard.json`: availability, JVM memory, HTTP rate, 5xx rate, response time, heap %, CPU %, live threads) is unchanged and still imported by hand: Dashboards > New > Import, then pick the Prometheus data source.

**Job metrics** (PRD FR-7.1, design in ADR 011). Names as Prometheus shows them:

| Metric | Type | Tags | Recorded by | Meaning |
|---|---|---|---|---|
| `jobs_queue_depth` | gauge | `queue` = `scheduled`, `ready`, `processing` | scheduler role | `ZCARD` of each Redis queue |
| `jobs_dead` | gauge | none | scheduler role | Rows with status `DEAD`, counted in PostgreSQL |
| `workers_active` | gauge | none | scheduler role | Worker heartbeat keys in Redis |
| `jobs_executed_total` | counter | `type`, `outcome` | worker, reaper | Finished attempts. `outcome` is `SUCCEEDED`, `FAILED`, `TIMEOUT`, `WORKER_LOST` or `FENCED` |
| `jobs_attempt_duration_seconds` | histogram | `type` | worker | Handler run time per attempt (not recorded for `WORKER_LOST`) |
| `jobs_retries_total` | counter | `type` | worker, reaper | Failed attempts scheduled to run again |
| `jobs_lease_expired_total` | counter | none | reaper | Jobs taken back from a worker that stopped renewing its lease |
| `jobs_schedule_lag_seconds` | histogram | none | worker | `started_at - run_at` when a worker claims a job |

- **Bounded labels:** `type` is a registered handler type, or `unknown` for anything else. No metric is labelled with a job id, user id, worker id or payload value. A test checks this after real jobs run.
- **Gauges come from one role:** queue depth, DEAD count and live workers are the same number whichever process reads them, so only the scheduler role registers them (a worker would repeat them and a `sum` would multiply them). The dashboard uses `max`. Each value is read at most once per `cloudtask.metrics.gauge-cache-ttl` (default `5s`), and a scrape waits at most `cloudtask.metrics.gauge-read-timeout` (default `1s`) for each reading. If Redis or PostgreSQL cannot be read in time, the gauge reports `NaN`, the panel shows a gap, and every other metric of the scrape is still returned (a slow read finishes in the background; no second read starts meanwhile).
- **What the counters do not say:** an attempt whose worker lost its lease but kept running is counted twice, as `WORKER_LOST` by the reaper and as `FENCED` by the worker (the `job_attempts` table has both rows too). `jobs_retries_total` counts automatic retries only; an admin retry of a DEAD job is not counted (`jobs_dead` drops instead).
- **`jobs_dead` instead of `jobs_dead_total`:** the Prometheus client strips `_total` from gauge names because the suffix is reserved for counters.
- **Histograms:** duration and lag have fixed buckets (duration 10 ms to 1 h, lag 100 ms to 5 min), so Grafana computes p50 and p95 across all workers with `histogram_quantile`.
- **Logs:** every log line printed by the worker and the scheduler while it handles a job carries `[jobId=... workerId=... attempt=...]` (SLF4J MDC, pattern `logging.pattern.level`), including lines from handlers. Each state transition has one log line: `job queued`, `job claimed`, `job finished`, `job failed, retry scheduled`, `job dead` and the reaper's recovery lines. Payloads are never logged.

The dashboard panels: active workers (heartbeats and worker targets UP), DEAD jobs, lease expirations in the last 15 min, failure rate, queue depth by queue, throughput by outcome, failures and retries by type, attempt duration p50/p95 by type, schedule lag p50/p95, and the `up` state of each worker target.

To fill the panels locally, start the stack with three workers and submit a mix of jobs:

```bash
docker compose up -d --build --scale worker=3
TOKEN=...   # from POST /api/v1/auth/login
for i in $(seq 1 200); do
  curl -s -o /dev/null -X POST localhost:8080/api/v1/jobs -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' \
    -d "{\"type\":\"demo.work\",\"maxAttempts\":3,\"payload\":{\"durationMs\":$((RANDOM % 2000)),\"failProbability\":0.3}}"
done
```

![CloudTask Jobs dashboard: active workers, DEAD jobs, lease expirations, failure rate, queue depth by queue and throughput by outcome](docs/images/jobs-dashboard-overview.png)

![CloudTask Jobs dashboard: failures and retries by type, attempt duration p50/p95, schedule lag p50/p95 and worker scrape targets](docs/images/jobs-dashboard-retries.png)

*200 demo.work jobs with 30% injected failures on 3 workers: 192 succeeded and 8 exhausted their retries and went to the DLQ. The queues drained to zero and no job was lost.*

**Verified run.** Prometheus showed 93 `FAILED` and 192 `SUCCEEDED` attempts and 85 retries. The numbers add up: 93 failed attempts = 85 retries + 8 final failures, and 192 succeeded + 8 dead = 200 jobs. The cumulative failure share was 32.6% (93 of 285 attempts); the 5-minute failure-rate panel read 29.0% in steady state. The p50/p95 values on the dashboard are estimates from fixed histogram buckets, not exact percentiles. This run checks that the metrics are correct; it is **not** a benchmark. Throughput and latency numbers come from the F8 load test.

The v1 dashboard (HTTP and JVM):

![CloudTask Grafana dashboard: availability and traffic](docs/images/cloudtask-grafana-dashboard1.png)

![CloudTask Grafana dashboard: JVM and application metrics](docs/images/cloudtask-grafana-dashboard2.png)

---

## Testing

Run the suite (Docker must be running; Testcontainers starts PostgreSQL 18 and Redis 7):

```bash
./mvnw test
```

Unit tests (JUnit 5, Mockito) cover the job state machine, retry policy, address policy, handlers and JWT handling. Integration tests run the full application against real PostgreSQL and Redis. They cover:

- authentication, token refresh, rotation and logout revocation;
- task ownership, authorization boundaries and rate limiting;
- Actuator health, including Redis down;
- the job API, idempotency and cancel races, active-job limit, and request-size limit;
- the scheduler, Redis Lua scripts, atomic claims, leases and fencing;
- retries, reaper recovery, graceful shutdown and the admin API;
- workflows: a diamond on two workers, failure propagation, admin retry, duplicate completions, a lost enqueue, cancel and ownership. The DAG validator also runs against 200 random DAGs and 200 random graphs with a cycle;
- the webhook handler and its SSRF protections.

### Chaos and load tests

The scripts need Docker, Python 3, bash (Git Bash on Windows) and the `.env` file. They run in their own Compose project (`cloudtask-harness`, API on `127.0.0.1:18080`) and delete only that project's volumes.

```bash
bash scripts/chaos/run-all.sh          # every fault scenario; each prints PASS or FAIL
bash scripts/chaos/d-flush-redis.sh    # one scenario (KEEP_STACK=1 keeps the containers for inspection)
bash scripts/load/run.sh               # load test, results in target/load/results.csv
bash scripts/load/f8-suite.sh          # the full measurement suite behind docs/BENCHMARKS.md (about 2 hours)
```

| Scenario | Fault | Expected |
|---|---|---|
| `a-kill-worker` | `SIGKILL` one of two workers mid-job | Its jobs end `WORKER_LOST`, then succeed on the other worker |
| `b-kill-scheduler` | Scheduler down for 60 s | Due jobs wait as `PENDING`, then all run |
| `c-restart-redis` | Redis restart during submits | All accepted jobs succeed |
| `d-flush-redis` | `FLUSHALL` mid-load | The reconciler rebuilds the queues from PostgreSQL |
| `e-pause-postgres` | PostgreSQL frozen for 20 s | Submits retry with their `Idempotency-Key`; all jobs succeed |
| `f-idempotency` | 50 concurrent submits with one key | One `201`, 49 `200`, one job, one attempt |

Every scenario checks that no accepted job is missing, all jobs succeed, no job has two `SUCCEEDED` attempts, and no workflow job started before its parents succeeded. All six scenarios passed on the author's laptop before the promoter fix described under Performance; a rerun after the fix is pending.

### Performance

Measured on one Windows laptop (4 cores, 8 GB RAM) where the API, scheduler, workers, PostgreSQL, Redis and the load generator all share the same CPUs, with `demo.work` jobs that sleep 50 ms. Full tables, method and caveats are in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

- Throughput levels off at about 47 to 56 jobs/s with 1, 2 and 3 workers (medians of 3 runs). More workers did not help.
- The limit is the scheduler's promote loop: it moves 100 jobs per round, one database transaction per job, then waits 1 s. A second scheduler container raised the rate to 85 jobs/s in one drain run. Disk flushes in PostgreSQL are not the limit.
- Below saturation (20 submits per second) a job takes about 1 to 2 s from submit to finish, mostly waiting for the next promote run and worker poll.
- The load test found a real bug (a worker could drop a job the scheduler had just promoted, delaying it up to 60 s). It is fixed and covered by a test.

These are measurements of this setup, not capacity claims. They will be measured again at the end of the project.

---

## Architectural Trade-offs

- **Monolith with role profiles vs. microservices:** One codebase and one Docker image run as `api`, `scheduler` or `worker`. Workers scale on their own (`--scale worker=N`) without network APIs or contracts between services. New code lives in feature packages (`job`, `queue`, `scheduler`, `worker`, `workflow`). The cost: all roles share one database and are deployed together, and a worker still starts the web server and security chain.
- **PostgreSQL as source of truth, Redis as a rebuildable queue:** Every job state lives in PostgreSQL. Redis only holds sorted-set queues, which the reconciler rebuilds from the database (ADR 002). A Redis wipe loses no jobs. The cost: every change writes to both stores, and a job missing from Redis waits up to one reconcile interval (60 s) before it is enqueued again.
- **Leases and fencing vs. Redis locks:** Correctness comes from conditional SQL updates (`WHERE status = 'RUNNING' AND attempt = ? AND locked_by = ?`), not from a lock or TTL (ADR 003). A worker that lost its lease cannot overwrite a newer result. The cost: delivery is at-least-once, so handlers must be idempotent, and a crashed worker's job waits for its lease (30 s) to expire before it is recovered.
- **Dead-letter queue as a status vs. a separate queue:** A dead job is a `DEAD` row with its full attempt history, queryable and retryable through the admin API (ADR 006). There is no second structure to keep consistent. The cost: dead jobs stay in the main `jobs` table until an admin deletes them or a cleanup job removes their attempts.
- **Stateless JWT with rotating refresh tokens vs. server-side sessions:** Any instance can verify an access token without shared session storage. Refresh tokens are stored as SHA-256 hashes and rotated on every use, so logout and reuse are enforced in the database. The cost: an access token cannot be revoked; it stays valid until it expires (1 hour by default).
- **In-memory Bucket4j vs. a distributed store:** Per-user token buckets live in a `ConcurrentHashMap` in the API process. This adds no network call per request. The cost: limits are per JVM, so they are not shared across API replicas and reset on every restart.
- **Synchronous audit logging vs. events:** Task changes, job submit and cancel, registration, token refresh and logout write their audit row in the same database transaction as the change. A change cannot commit without its audit row. The cost: one extra insert on each of these requests.
- **Dependency counter vs. polling parents:** Each workflow job stores how many parents it still waits for, and the parent's success decrements it in the same transaction (ADR 008). A child is released the moment its last parent commits, with no scan. The cost: one row lock per workflow serializes successes inside the same workflow, and the counter must stay right, so the reconciler releases any `BLOCKED` job whose counter is 0.
- **Lossy Pub/Sub events vs. a durable stream:** Live updates go through Redis Pub/Sub, which stores nothing (ADR 009). It adds no table, no trimming and no acknowledgements. The cost: an event published while an API instance is disconnected is gone, so the dashboard re-reads the job list over REST on every (re)connect, and every API instance receives every event.
- **Polling workers vs. push:** Workers poll `jobs:ready` every 200 ms after finding work, backing off to 1 s when idle. This keeps the worker simple and needs no Redis pub/sub. The cost: up to about 1 s of extra latency before an idle worker picks up a job.

---

## Known Limitations

- **Single-host deployment:** Compose runs every service on one EC2 instance. The host is a single point of failure, and each deploy rebuilds and restarts the app container, so the API is briefly unavailable.
- **Single database and Redis:** One PostgreSQL instance with no replicas, and only the application's default HikariCP pool (no PgBouncer). One Redis instance with no replication. While Redis is down, jobs are accepted but not promoted or run, and `/actuator/health` returns `503`.
- **Rate limiting:** Bucket state is per process, resets on restart, and is never evicted (one bucket per user who has made a request). `/api/v1/auth/**` is excluded, so login attempts are not rate limited.
- **At-least-once delivery:** A job can run twice after a worker crash or lost lease. `http.webhook` receivers should deduplicate on `X-Request-Id`.
- **Priority starvation:** Low-priority jobs can wait indefinitely while higher-priority jobs keep arriving.
- **Workflows:** There is no list endpoint (`GET /workflows/{id}` only), no per-job delay inside a workflow, and no way to cancel or delete one job of a workflow on its own. A workflow job's payload is shown by `GET /jobs/{id}`, not by the workflow.
- **Observability gaps:** No alert rules. Logs are plain text, not JSON. Gauges are cached for up to 5 s. The per-user rate limit is not a metric. Locally, Grafana keeps the password `admin` if `GRAFANA_ADMIN_PASSWORD` is not set (reachable on loopback only); the production profile refuses to start without it. The v1 dashboard is still imported by hand, and a restarted Grafana container keeps it, but a recreated one does not (no volume).
- **Live dashboard:** Events can be lost or arrive out of order; the table is only exact right after a (re)connect. The JWT is checked when the socket connects, so an open socket keeps receiving events after the token expires. The page lists the newest 100 jobs.
- **Recurring jobs:** No update endpoint (delete and create again), no pause, no list of past fires, and `schedule_fires` rows are only removed with their schedule. A schedule cannot set `delaySeconds`, `maxAttempts` or `timeoutSeconds` (defaults apply). A fire skipped because the owner is at the active-job limit is not retried. The scheduler polls every `cloudtask.scheduler.poll-interval` (1 s), so a job appears up to about a second after its fire time.
- **No real email:** `tasks.daily-digest` uses `LoggingEmailSender`, which only logs that a message would be sent. Users have no email address field.

---

## Future Enhancements

Planned work, **not implemented**:

- [ ] **Shared rate limiting:** Redis-backed buckets shared across API replicas, and a rate limit on login.
- [ ] **Docs and interview pack (F11).**

---

## License & Author

Distributed under the MIT License. See [LICENSE](LICENSE) for more information.

Mohan R – [GitHub](https://github.com/mkalki)
