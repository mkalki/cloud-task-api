# ☁️ CloudTask

CloudTask is a production-oriented RESTful Task Management API built with Spring Boot. It demonstrates how to build, secure, test, containerize, deploy, and monitor a real-world backend application.

The system provides REST APIs for task management, authentication, authorization, audit logging, and administration, with PostgreSQL persistence, Flyway migrations, Docker, GitHub Actions CI/CD, AWS EC2 deployment, Prometheus metrics, and Grafana monitoring.

---

## 📋 Table of Contents

- [Overview](#-overview)
- [Architecture](#️-architecture)
- [Tech Stack](#️-tech-stack)
- [Key Features](#-key-features)
- [System Design](#-system-design)
- [Getting Started](#-getting-started)
- [Profiles](#-profiles)
- [API Documentation](#-api-documentation)
- [Testing](#-testing)
- [Observability](#-observability)
- [CI/CD](#-cicd)
- [AWS EC2 Deployment](#-aws-ec2-deployment)
- [Project Structure](#-project-structure)
- [Interview Talking Points](#-interview-talking-points)
- [Future Enhancements](#-future-enhancements)

---

## 🎯 Overview

CloudTask is designed as a production-oriented monolithic backend for secure task management.

### Core Goals

- Build a layered Spring Boot REST API
- Implement secure JWT authentication and authorization
- Enforce user ownership and data isolation
- Persist data reliably with PostgreSQL and Flyway
- Protect APIs with rate limiting
- Validate behavior with unit and integration testing
- Automate CI/CD using GitHub Actions
- Deploy the application to AWS EC2 using Docker Compose
- Monitor the application using Actuator, Prometheus, and Grafana

---

## 🏗️ Architecture

CloudTask follows a layered architecture with security, persistence, CI/CD, and observability around the application.

```text
┌─────────────────────────┐
│        Client           │
│  REST API / Swagger UI  │
└────────────┬────────────┘
             │ HTTP
             ▼
┌─────────────────────────┐
│   Spring Boot API       │
│                         │
│ JWT Authentication      │
│ Rate Limit Filter       │
│ Spring Security         │
│ Controllers             │
│ Services                │
│ Repositories            │
└───────┬─────────┬───────┘
        │         │
        │         └─────────────────────┐
        ▼                               ▼
┌───────────────────┐        ┌────────────────────┐
│    PostgreSQL     │        │ Spring Boot        │
│                   │        │ Actuator / Metrics │
│ JPA / Hibernate   │        └─────────┬──────────┘
│ Flyway Migrations │                  │
└───────────────────┘                  ▼
                              ┌────────────────────┐
                              │    Prometheus      │
                              │ Metric Collection  │
                              └─────────┬──────────┘
                                        │
                                        ▼
                              ┌────────────────────┐
                              │      Grafana       │
                              │ Monitoring Dashboard│
                              └────────────────────┘
```

### Deployment Architecture

```text
┌──────────────┐
│    GitHub    │
└──────┬───────┘
       │
       ▼
┌──────────────────────┐
│ GitHub Actions CI    │
│ Build + Test         │
└─────────┬────────────┘
          │ success
          ▼
┌──────────────────────┐
│ GitHub Actions CD    │
│ SSH Deployment       │
└─────────┬────────────┘
          │
          ▼
┌─────────────────────────────────┐
│           AWS EC2               │
│                                 │
│        Docker Compose           │
│                                 │
│ ┌─────────────┐ ┌────────────┐ │
│ │ CloudTask   │ │ PostgreSQL │ │
│ │ API :8080   │ │    :5432   │ │
│ └──────┬──────┘ └────────────┘ │
│        │                        │
│        ▼                        │
│ ┌─────────────┐ ┌────────────┐ │
│ │ Prometheus  │ │  Grafana   │ │
│ │    :9090    │ │   :3000    │ │
│ └─────────────┘ └────────────┘ │
└─────────────────────────────────┘
```

---

## 🛠️ Tech Stack

| **Category** | **Technology** | **Purpose** |
|---|---|---|
| **Language** | Java 21 | Application development |
| **Backend** | Spring Boot 3 | REST API and application framework |
| **Web** | Spring Web / Tomcat | HTTP and REST endpoints |
| **Security** | Spring Security | Authentication and authorization |
| **Authentication** | JWT | Stateless access-token authentication |
| **Refresh Tokens** | JWT refresh-token flow | Access-token renewal |
| **Password Security** | BCrypt | Password hashing |
| **Database** | PostgreSQL 18 | Persistent relational storage |
| **Persistence** | Spring Data JPA / Hibernate | ORM and data access |
| **Migration** | Flyway | Version-controlled database migrations |
| **Validation** | Jakarta Validation | Request validation |
| **API Documentation** | OpenAPI / Swagger UI | Interactive API documentation |
| **Rate Limiting** | Bucket4j | Per-user token-bucket rate limiting |
| **Audit Logging** | Custom audit logging | User activity and request auditing |
| **Unit Testing** | JUnit 5 / Mockito | Isolated business-logic testing |
| **Integration Testing** | Spring Boot Test / Testcontainers | Full application and database integration testing |
| **Containerization** | Docker | Application containerization |
| **Orchestration** | Docker Compose | Local and EC2 multi-container deployment |
| **CI/CD** | GitHub Actions | Automated build, test, and deployment |
| **Cloud** | AWS EC2 | Application hosting |
| **Monitoring** | Spring Boot Actuator | Health and application metrics |
| **Metrics** | Micrometer / Prometheus | Metrics instrumentation and collection |
| **Visualization** | Grafana | Monitoring dashboards |
| **Build Tool** | Maven | Dependency and build management |

---

## ✨ Key Features

### 1. **Task Management**

- Create, retrieve, update, and soft-delete tasks
- Task ownership
- Task priority and status
- Pagination
- Sorting
- Dynamic filtering using JPA Specifications
- Search across multiple task fields

### 2. **Authentication & Authorization**

- User registration
- User login
- JWT-based authentication
- Refresh tokens
- Role-based authorization
- `USER` and `ADMIN` roles
- BCrypt password hashing
- Ownership validation for protected resources

### 3. **Security**

- Spring Security
- JWT authentication filter
- User ownership enforcement
- Collection-level task isolation
- Per-user rate limiting with Bucket4j
- Correct `401`, `403`, `404`, and `429` HTTP behavior

### 4. **Audit Logging**

- Audit logging for important actions
- User activity tracking
- IP address capture
- User-Agent capture
- Request context handling

### 5. **Database & Persistence**

- PostgreSQL
- Spring Data JPA
- Hibernate
- Flyway database migrations
- JPA auditing
- Soft delete
- Persistent Docker volume

### 6. **Testing**

- JUnit 5 unit tests
- Mockito-based service tests
- Spring Boot integration tests
- PostgreSQL integration testing with Testcontainers
- Authentication and JWT integration testing
- Task ownership and authorization integration testing
- Rate-limit integration testing
- Actuator health endpoint testing
- Meaningful coverage focused on important behavior and security boundaries

### 7. **CI/CD**

- GitHub Actions CI
- Automated Maven build and test execution
- Continuous deployment after successful CI
- SSH-based EC2 deployment
- `git fetch` + `git reset --hard origin/main`
- Docker Compose rebuild and startup
- Post-deployment application health checks
- Deployment failure when the application does not become healthy

### 8. **Observability**

- Spring Boot Actuator
- `/actuator/health`
- `/actuator/prometheus`
- Prometheus metric collection
- Grafana dashboards
- Application availability monitoring
- HTTP request-rate monitoring
- HTTP 5xx error-rate monitoring
- HTTP response-time monitoring
- JVM memory and heap monitoring
- Process CPU monitoring
- JVM live-thread monitoring
- Failure and recovery verification

---

## 🔧 System Design

### Request Flow

```text
Client
  │
  ▼
JWT Authentication
  │
  ▼
Rate Limit Filter
  │
  ▼
Spring Security
  │
  ▼
Controller
  │
  ▼
Service
  │
  ▼
Repository
  │
  ▼
PostgreSQL
  │
  ▼
HTTP Response
```

### Authentication Flow

```text
Client
  │
  ├── POST /auth/register
  │
  └── POST /auth/login
           │
           ▼
      Authentication
           │
           ▼
      Access Token
           │
           ▼
  Authorization: Bearer <JWT>
           │
           ▼
      Protected API
```

### Refresh Token Flow

```text
Access Token Expires
        │
        ▼
POST /auth/refresh
        │
        ▼
Validate Refresh Token
        │
        ▼
Issue New Token Pair
```

### Rate Limiting Flow

```text
Authenticated Request
        │
        ▼
   RateLimitFilter
        │
        ▼
   User ID Bucket
        │
        ▼
Token Available?
   │          │
  YES         NO
   │          │
   ▼          ▼
Continue    HTTP 429
Request     Retry-After
```

---

## 🚀 Getting Started

### Prerequisites

- Java 21
- Docker
- Docker Compose
- Git
- Maven Wrapper included in the project

### Clone the Repository

```bash
git clone https://github.com/mkalki/cloud-task-api.git
cd cloud-task-api
```

### Environment Variables

Create a `.env` file in the project root:

```env
POSTGRES_DB=cloudtask
POSTGRES_USER=cloudtask
POSTGRES_PASSWORD=your_database_password

JWT_SECRET=your_long_random_jwt_secret
```

Never commit `.env` to GitHub.

Add this to `.gitignore`:

```text
.env
```

---

## 🐳 Running with Docker

Build and start the application stack:

```bash
docker compose up -d --build
```

Check running containers:

```bash
docker compose ps
```

View CloudTask logs:

```bash
docker compose logs app
```

Stop the stack:

```bash
docker compose down
```

The PostgreSQL data is stored in a persistent Docker volume.

To remove the database volume as well:

```bash
docker compose down -v
```

> **Warning:** `docker compose down -v` deletes the PostgreSQL volume and its stored database data.

Redis runs inside the Compose network with AOF persistence (`redis_data` volume) and no published host port. To reach it from your machine while debugging, add the dev override, which publishes it on `127.0.0.1:6379` only:

```bash
docker compose -f compose.yaml -f compose.dev.yaml up -d
```

---

## 🧩 Profiles

One codebase and one Docker image run in three roles, selected with Spring profiles:

| **Profile** | **Role** |
|---|---|
| `api` | REST API (auth, tasks, jobs) |
| `scheduler` | Releases due jobs to the Redis ready queue and rebuilds the queues from PostgreSQL (F2) |
| `worker` | Claims jobs from Redis and runs them (F3a). Compose runs it as its own service (F3c) |

With no profile set, the app runs as `api,scheduler` (`spring.profiles.default`), so the current deploy and tests behave as before. To pick roles explicitly:

```bash
SPRING_PROFILES_ACTIVE=worker java -jar cloud-task.jar
```

The `scheduler` role runs the promote loop and the reconciler (see "Scheduler" below). The `worker` role starts one worker (see "Worker" below). The `api` role class still holds no logic.

Redis connection settings:

| **Env var** | **Default** |
|---|---|
| `REDIS_HOST` | `localhost` (`redis` in Compose) |
| `REDIS_PORT` | `6379` |

`/actuator/health` reports `db` and `redis` separately. If Redis is down, overall health is `DOWN` (HTTP 503) but `/tasks` keeps working.

---

## 📚 API Documentation

CloudTask uses OpenAPI and Swagger UI for interactive API documentation.

Swagger UI provides:

- REST endpoint discovery
- Request and response schemas
- Interactive endpoint testing
- JWT authorization support

### Local

```text
http://localhost:8080/swagger-ui/index.html
```

### AWS EC2

```text
http://<EC2_PUBLIC_IP>:8080/swagger-ui/index.html
```

---

## 🔐 REST API

### Authentication Endpoints

| **Method** | **Endpoint** | **Description** |
|---|---|---|
| POST | `/auth/register` | Register a new user |
| POST | `/auth/login` | Authenticate and receive tokens |
| POST | `/auth/refresh` | Refresh an access token |

### Task Endpoints

| **Method** | **Endpoint** | **Description** |
|---|---|---|
| GET | `/tasks` | Get tasks belonging to the authenticated user |
| POST | `/tasks` | Create a new task |
| GET | `/tasks/{id}` | Get a task by ID |
| PUT | `/tasks/{id}` | Update a task |
| DELETE | `/tasks/{id}` | Soft-delete a task |

Protected endpoints require:

```http
Authorization: Bearer <JWT_TOKEN>
```

### Job Endpoints

Jobs are background work items. A submitted job moves `PENDING` -> `QUEUED` when its run time arrives (scheduler), then `RUNNING` -> `SUCCEEDED` when a worker runs it. A failed run goes back to `PENDING` with a backoff delay until its attempts are used up, then the job is `DEAD` (see "Reliability"). Without a process in the `worker` role a job stays `QUEUED`. Job endpoints live under `/api/v1` like the others.

| **Method** | **Endpoint** | **Description** |
|---|---|---|
| POST | `/jobs` | Submit a job. Returns `201`, or `200` with the original job when the `Idempotency-Key` header was already used |
| GET | `/jobs` | List your jobs without their payloads. Supports `page`, `size` (1-100), `sort` (`createdAt`, `updatedAt`, `runAt`, `priority`, `status`, `type`, optionally `,asc` or `,desc`), `status`, `type` |
| GET | `/jobs/{id}` | Get one job with its attempts. Other users' jobs return `404` |
| POST | `/jobs/{id}/cancel` | Cancel a job that has not finished. Cancelling twice is a no-op; finished jobs return `409` |

Submit request body:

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

Only `type` is required. Use `runAt` (ISO-8601 UTC) or `delaySeconds`, not both. Valid types are the registered handlers (currently `demo.work`, `http.webhook`, `maintenance.cleanup` and `tasks.daily-digest`).

| **Rule** | **Result** |
|---|---|
| Unknown type, out-of-range field, `runAt` more than 365 days ahead, a payload the handler rejects | `400` |
| A `maintenance.cleanup` job with `scope: GLOBAL` from a user without the ADMIN role | `403` |
| Payload larger than 64 KB, or request body larger than 72 KB | `413` |
| Missing or invalid token | `401` |
| Too many requests, or the active-job limit is reached | `429` |

Notes on responses:

- `GET /jobs` rows omit `payload` and `attempts`. Read them from `GET /jobs/{id}`.
- `413` can come before `401`. The request-size filter runs before authentication, so an oversized body is refused without a token check and never reaches the JSON parser.
- A retry with an `Idempotency-Key` that already created a job returns `200` with that job, even when the user is at the active-job limit. Only a new key gets `429`.
- An unknown job `type` returns `400` listing the valid types; the submitted value is not echoed back.

Job settings (defaults shown):

| **Property** | **Default** | **Meaning** |
|---|---|---|
| `cloudtask.jobs.max-active-per-user` | `1000` | Most BLOCKED, PENDING, QUEUED or RUNNING jobs one user may hold |
| `cloudtask.jobs.max-payload-bytes` | `65536` | Largest accepted payload (serialized JSON) |
| `cloudtask.jobs.max-schedule-ahead-days` | `365` | Furthest in the future a job may be scheduled |
| `cloudtask.request-size.rules[n].method` / `.path` / `.max-size` | `POST` `/api/v1/jobs` `72KB` | Largest request body per path. Bodies above it get `413` before they are parsed. Setting any rule replaces the default list |

### Admin Endpoints

`ROLE_ADMIN` only. No token returns `401`, a normal user `403`. Every call is written to `audit_logs`.

| **Method** | **Endpoint** | **Description** |
|---|---|---|
| GET | `/admin/workers` | Live workers (id, `startedAt`, `runningJobs`, `concurrency`, `lastHeartbeatAt`), oldest start first. `runningJobs` is the count at the worker's last heartbeat, so it can be a few seconds old |
| GET | `/admin/jobs?status=DEAD&page=0&size=20` | Jobs of all users in one status (default `DEAD`, the dead-letter queue), most recently changed first. No payload. `size` 1 to 100 |
| POST | `/admin/jobs/{id}/retry` | `DEAD` -> `PENDING`, `attempt` back to 0, runs now. `409` if the job is not `DEAD`, `404` if unknown |
| DELETE | `/admin/jobs/{id}` | Permanently deletes a `DEAD` job and its attempts (`204`). `409` if the job is not `DEAD` |
| GET | `/admin/queues` | Entries in `jobs:scheduled`, `jobs:ready` and `jobs:processing` |

The admin role is set in the database (`update users set role = 'ADMIN' where username = '...'`). Registration always creates `USER`.

### Scheduler

PostgreSQL is the source of truth. Redis holds two queues that can be rebuilt at any time (ADR 002):

| **Redis key** | **Type** | **Content** |
|---|---|---|
| `jobs:scheduled` | sorted set | member `priority:jobId`, score = run time in epoch ms |
| `jobs:ready` | sorted set | member `jobId`, score = `(9 - priority) * 10^14 + epoch ms`, so priority 9 comes first and equal priorities are first in, first out |
| `jobs:processing` | sorted set | member `jobId`, score = lease deadline in epoch ms. Written by workers |

- **Submit** commits the row, then adds the job to `jobs:scheduled`. If Redis is down the request still succeeds and the reconciler adds the job later.
- **Promote** runs every `poll-interval`. One Lua script moves due jobs from `jobs:scheduled` to `jobs:ready`. The scheduler then runs `UPDATE ... WHERE status = 'PENDING'` to set `QUEUED`. Several scheduler instances may run at once; each job is moved once.
- **Cancel** sets the row to `CANCELLED` first, then removes the job from Redis. A cancelled row is never promoted, even if the Redis removal failed.
- **Reconcile** runs at startup and every `reconcile-interval`. It writes every `PENDING` row to `jobs:scheduled` every `QUEUED` row that is in neither `jobs:ready` nor `jobs:processing` to `jobs:ready`, and every `RUNNING` row that is missing from `jobs:processing` back into it with the lease deadline stored in PostgreSQL. After `FLUSHALL` on Redis nothing is lost.
- **Reap** runs every `reaper-interval` and recovers jobs whose worker vanished (see "Reliability").
- Low-priority jobs can wait indefinitely while higher-priority jobs keep arriving. This is accepted.

| **Property** | **Default** | **Meaning** |
|---|---|---|
| `cloudtask.scheduler.enabled` | `true` | Turns the promote loop and periodic reconciler off (tests use this) |
| `cloudtask.scheduler.poll-interval` | `PT1S` | Pause between promote runs |
| `cloudtask.scheduler.promote-batch-size` | `100` | Most jobs moved per promote run |
| `cloudtask.scheduler.reconcile-interval` | `PT60S` | Pause between reconcile runs |
| `cloudtask.scheduler.reconcile-batch-size` | `500` | Rows read per page while reconciling |
| `cloudtask.scheduler.reaper-interval` | `PT5S` | Pause between reaper runs |
| `cloudtask.scheduler.reap-batch-size` | `100` | Most expired rows and most expired `jobs:processing` entries handled per reaper run |

### Worker

A process started with `SPRING_PROFILES_ACTIVE=worker` runs one worker (ADR 003). It claims jobs, runs their handler and writes the result. Several workers can run at once, on one machine or many.

1. **Claim.** `claim.lua` takes the best id from `jobs:ready` and adds it to `jobs:processing` with score = now + lease, in one atomic step. Then one SQL update moves the row `QUEUED` -> `RUNNING` (`attempt` + 1, `locked_by`, `lease_expires_at`, `started_at`). If it changes no row (the job was cancelled, or is still `PENDING` because the promoter had not finished), the worker removes the id from `jobs:processing` and moves on. The reconciler brings a still-`PENDING` job back within its interval (60 s by default).
2. **Lease.** While the handler runs, every `lease-ms / 3` the worker extends the deadline in Redis (`renew_lease.lua`, returns 1 or 0) and in the database. If either says the job is no longer held, the handler is interrupted and no result is reported.
3. **Result.** `UPDATE ... WHERE id = ? AND status = 'RUNNING' AND attempt = ? AND locked_by = ?`. A run whose lease was lost or whose job was cancelled matches no row: its result is ignored, an attempt row with outcome `FENCED` is stored and the log says `fenced result ignored`. Success gives `SUCCEEDED`. A failure or timeout is handed to the failure service, which retries or kills the job (see "Reliability"); `last_error` is cut to 4 KB.
4. **Attempts.** Every run writes one `job_attempts` row: worker, start, end, outcome (`SUCCEEDED`, `FAILED`, `TIMEOUT`, `WORKER_LOST`, `FENCED`), error, duration.
5. **Timeout.** The handler runs in a `Future`. After `timeoutSeconds` it is cancelled with an interrupt and the attempt is `TIMEOUT`. Java cannot kill a thread: a handler that ignores interrupts keeps running. The fence still rejects its late result, and the lease runs out because the worker stops renewing it.
6. **Delivery is at-least-once.** A job can run twice after a crash or a lost lease, so handlers must be idempotent.

A worker takes a job only when it has a free slot, so a queue of 1000 jobs does not pile up inside one worker. When the queue is empty it polls every `poll-min-ms`, backing off to `poll-max-ms`. On shutdown it stops claiming and waits up to `shutdown-grace` (30 s by default) for running jobs; leases keep being renewed during that wait. Jobs still running afterwards are interrupted and report nothing: their row stays `RUNNING` until the lease expires and the reaper recovers them.

| **Property** | **Default** | **Meaning** |
|---|---|---|
| `cloudtask.worker.enabled` | `true` | Starts one worker in the `worker` profile (tests set `false` and create workers themselves) |
| `cloudtask.worker.concurrency` | `4` | Jobs one worker runs at the same time |
| `cloudtask.worker.lease-ms` | `30000` | How long a claim holds a job without renewal. Renewed every third of it |
| `cloudtask.worker.poll-min-ms` | `200` | Pause between polls right after work was found |
| `cloudtask.worker.poll-max-ms` | `1000` | Longest pause between polls while the queue is empty |
| `cloudtask.worker.shutdown-grace` | `30s` | How long a stopping worker waits for running jobs. Keep `spring.lifecycle.timeout-per-shutdown-phase` (45 s) above it and the container `stop_grace_period` (60 s) above both |
| `cloudtask.worker.heartbeat-interval` | `5s` | How often the worker rewrites its `worker:{id}:hb` key |
| `cloudtask.worker.heartbeat-ttl` | `15s` | Life of the heartbeat key without a refresh. Must be longer than the interval |

Run locally (after the API and Redis are up, with the same database settings as the API):

```bash
SPRING_PROFILES_ACTIVE=worker SERVER_PORT=8081 java -jar cloud-task.jar
```

The worker still starts the web server and security chain of the shared image, so it needs its own port when it shares a host with the API. Compose does this for you (see "Running workers" below).

Built-in handler in this release: `demo.work` with payload `{"durationMs": 0-60000, "failProbability": 0-1, "counterKey": "..."}`. All fields are optional and unknown fields are ignored. A bad value returns `400` at submit. `counterKey` is for tests: it counts runs and overlapping runs of the same key in Redis (`demo:counter:{ownerId}:{key}:runs|overlaps`, expire after 1 hour). The other handlers (`http.webhook`, `tasks.daily-digest`, `maintenance.cleanup`) are described under Handlers below.

### Running workers

`compose.yaml` runs one image in two services:

| **Service** | **Profiles** | **Notes** |
|---|---|---|
| `app` | `api,scheduler` | Owns the Flyway migrations. Has a health check. Publishes port 8080. Heap `-Xmx384m`, memory limit 640 MB |
| `worker` | `worker` | `SPRING_FLYWAY_ENABLED=false`, starts after `app` is healthy, no published port, no fixed container name. Actuator health on management port 8081 inside the container, used by its health check. Heap `-Xmx256m`, memory limit 448 MB |

Setting `SPRING_PROFILES_ACTIVE` replaces the default `api,scheduler`, which is why `app` names both roles explicitly. Without it the app would run no scheduler and jobs would stay `PENDING`.

```bash
docker compose up -d --build --scale worker=2    # two workers; the default is one
docker compose stop worker                       # graceful: waits for running jobs (up to 30 s)
docker compose kill worker                       # crash: running jobs stay RUNNING until their lease expires
```

**Heartbeat.** Each worker writes `worker:{id}:hb` (JSON: id, start time, running jobs, concurrency) every 5 s with a 15 s TTL. A graceful stop deletes the key; a crashed worker's key expires. The heartbeat is for display only. A job is recovered because its lease runs out, never because a heartbeat is missing (ADR 003, ADR 005).

**Graceful shutdown.** SIGTERM stops claiming, waits up to `shutdown-grace` for running jobs, then leaves the rest `RUNNING` with no result. In a local test, `docker compose stop worker` with two 12 s jobs running took 9 s and both ended `SUCCEEDED`.

**After `docker compose kill worker`.** The killed worker leaves the admin list about 10 s later (heartbeat TTL). Its jobs stay `RUNNING` until their lease (30 s) expires; the reaper then records `WORKER_LOST` and the job runs again on another worker. See "Reliability" for the commands.

**EC2.** CD starts one worker replica (`--scale worker=1`) and waits for both `/actuator/health` on the app and the worker container's health check. Check the memory limits against your instance size. The worker is not scraped by Prometheus yet (F7).

### Reliability

Failures are retried, hopeless jobs end in a queryable dead-letter queue, and the jobs of a crashed worker are taken over by another one (ADR 006, ADR 007). Delivery stays at-least-once: a recovered job can run twice, so handlers must be idempotent.

**Retry.** One class decides what happens to a failed run (`JobFailureService`), and it writes through `JobStateMachine` with the same fence as a success (`WHERE id = ? AND status = 'RUNNING' AND attempt = ? AND locked_by = ?`).

- A `PermanentJobFailure` (for example an HTTP 4xx from `http.webhook`) or a missing handler makes the job `DEAD` at once.
- Any other failure, and a timeout, makes the job `PENDING` again if `attempt < maxAttempts`, with `run_at = now + delay`. The delay is computed from the attempt that just failed. After the commit the job is put in `jobs:scheduled`; if Redis is down the reconciler repairs it.
- Otherwise the job is `DEAD`. `maxAttempts` 1 means no retry; 3 (the default) gives three attempt rows.
- A job cancelled while it runs is never retried: the failure is fenced and recorded as `FENCED`. A job waiting for its retry delay can still be cancelled.

**Backoff.** Full jitter: the wait after failed attempt `n` is a random value between 0 and `min(max-delay, base-delay * 2^(n-1))`. With the defaults the ceilings are 2 s, 4 s, 8 s, 16 s and so on up to 5 minutes. The random part keeps jobs that failed together from coming back together (ADR 007).

| **Property** | **Default** | **Meaning** |
|---|---|---|
| `cloudtask.jobs.retry.base-delay` | `2s` | Longest wait after the first failure |
| `cloudtask.jobs.retry.max-delay` | `5m` | Cap of the doubling. Not below `base-delay` |

**Dead-letter queue.** A dead job is a row with `status = 'DEAD'` in PostgreSQL, with `last_error` and all its attempts. There is no separate Redis structure (ADR 006). Administrators (`ROLE_ADMIN`, every call audited) use:

- `GET /api/v1/admin/jobs?status=DEAD` lists dead jobs of all owners, paged, without payloads.
- `POST /api/v1/admin/jobs/{id}/retry` sets `PENDING`, `attempt = 0`, `run_at = now` and enqueues the job. The old attempt rows stay as history, and the new run's attempts start again at `attempt_no` 1. `GET /jobs/{id}` lists attempts by start time, so the order is the order they happened. A retry does not count against `cloudtask.jobs.max-active-per-user`: the cap limits what a user submits, and an operator action must not fail because the owner is at the cap.
- `DELETE /api/v1/admin/jobs/{id}` removes a `DEAD` job and its attempts. Any other status returns `409`, so a job that may still run is never deleted.
- `GET /api/v1/admin/queues` returns the sizes of `jobs:scheduled`, `jobs:ready` and `jobs:processing`.

The audit actions are `ADMIN_JOBS_VIEWED`, `ADMIN_JOB_RETRIED`, `ADMIN_JOB_DELETED` and `ADMIN_QUEUES_VIEWED` (migration V13).

**Reaper.** The scheduler role runs it every `reaper-interval` (5 s). Every change is a conditional SQL update, so any number of scheduler instances may run it at once.

1. Rows that are `RUNNING` with an expired `lease_expires_at` are recovered: one `WORKER_LOST` attempt row (`started_at` from the job row, duration up to now), then the retry or dead rule above. The update also requires the lease to still be expired, so a lease renewed a moment ago is left alone. Two reapers on one job produce one attempt row and one retry. This works even if Redis lost `jobs:processing`.
2. Entries of `jobs:processing` whose deadline passed are checked against the row. `QUEUED` (a worker died between its Redis claim and its database claim): back to `jobs:ready`. `RUNNING` with a valid database lease: the row is left alone and only the stale entry is removed. Finished, missing or `PENDING`: the entry is junk and is removed. Removal is one Lua script that re-checks the deadline (`remove_expired.lua`), so a lease renewed in between is never deleted.

The late result of a worker that was presumed dead is rejected by the fence (attempt number and worker id) and stored as `FENCED`. After a Redis wipe the reconciler also restores the `jobs:processing` entry of every `RUNNING` row from its database lease, so a live worker's next renewal succeeds.

**Recovery time.** A job of a killed worker runs again within about lease (30 s) + reaper interval (5 s) + its retry delay (up to 2 s for the first retry).

**Try it** (needs `.env` with the database and JWT settings, and an admin user):

```bash
docker compose up -d --build --scale worker=2
# register and log in, then set TOKEN; make the user an admin for the admin calls
for i in $(seq 8); do curl -s -X POST localhost:8080/api/v1/jobs -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"type":"demo.work","payload":{"durationMs":40000},"timeoutSeconds":120}'; done
docker kill $(docker compose ps -q worker | head -n 1)
curl -s localhost:8080/api/v1/jobs/<id> -H "Authorization: Bearer $TOKEN"    # attempts: WORKER_LOST then SUCCEEDED
```

The measured run is in the pull request.


### Handlers

A job's `type` must be a registered handler (ADR 004). A payload is data: it can configure a handler but never adds code. Every handler checks its payload at submit time (400) and again when it runs.

#### http.webhook

Calls a URL on behalf of the job owner.

```json
{
  "type": "http.webhook",
  "payload": {
    "url": "https://hooks.example.com/notify",
    "method": "POST",
    "headers": { "X-Request-Id": "order-4711", "Authorization": "Bearer ..." },
    "body": { "event": "order.shipped" }
  }
}
```

| **Field** | **Rule** |
|---|---|
| `url` | Required. `http` or `https`, at most 2048 characters, no user name or password, no private or loopback IP address |
| `method` | `GET`, `POST`, `PUT`, `PATCH` or `DELETE`. Default `POST` |
| `headers` | Optional, at most 10. Allowed names: `Accept`, `Content-Type`, `User-Agent`, `Authorization`, `X-Request-Id`, `X-Webhook-Signature`, `X-Api-Key`. Values are text without line breaks |
| `body` | Optional, only with `POST`, `PUT` or `PATCH`. Text is sent as is. Any other JSON value is sent as JSON text with `Content-Type: application/json` |

Unknown payload fields are rejected.

**Result.** `2xx` succeeds. `408`, `429`, `5xx` and network failures (timeout, connection refused) are retryable failures: the job is retried with backoff until `maxAttempts` is used up. Any other status, a redirect without a `Location`, and a refused request are permanent failures: the job is `DEAD` after one attempt. `last_error` says which kind it was. Delivery is at-least-once, so the receiver may see the same call twice: send an `X-Request-Id` header and ignore repeats.

**SSRF protection.** The webhook handler runs inside our network, so it must not be a way to reach internal services or the cloud metadata address.

- Every connection goes through a DNS resolver that refuses the whole answer if any address is loopback, private (10/8, 172.16/12, 192.168/16), link-local (169.254/16, including 169.254.169.254), carrier-grade NAT (100.64/10), multicast, reserved, unspecified, or an IPv6 form of those (::1, fc00::/7, fe80::/10, IPv4-mapped, 6to4, Teredo). Apache connects to the addresses it was given, so a DNS name cannot change its answer between the check and the connection (DNS rebinding).
- IP addresses written into the URL are checked before connecting. Ambiguous forms such as `127.1` or `2130706433` are refused.
- Redirects are followed by the handler, at most 3, and each one is checked again from the start. On a redirect to another origin only Accept, User-Agent and Content-Type are sent on.
- The body is read up to a limit and the connection is then dropped. There are connect, read and total timeouts. There is no proxy and no automatic retry.
- Headers outside the allowlist (Host, Cookie, X-Forwarded-For, Content-Length ...) are refused.
- A host name that points to a private address passes the submit check (only IP literals can be judged then) and is refused when the job runs: the job becomes `DEAD`.
- The URL, headers and body never appear in logs or error messages.

| **Property** | **Default** | **Meaning** |
|---|---|---|
| `cloudtask.webhook.allow-loopback` | `false` | **Tests only.** Allows 127.0.0.0/8 and ::1 so a test can call a local server. Every other private range stays blocked. Never set it in production |
| `cloudtask.webhook.connect-timeout-ms` | `5000` | Longest wait to open a connection |
| `cloudtask.webhook.read-timeout-ms` | `10000` | Longest wait for the next bytes of a response |
| `cloudtask.webhook.total-timeout-ms` | `30000` | Longest time for one call, redirects included |
| `cloudtask.webhook.max-response-bytes` | `1048576` | Response bytes read before the connection is dropped |
| `cloudtask.webhook.max-redirects` | `3` | Redirects followed (0 to 10) |

The job's own `timeoutSeconds` (default 300) still applies on top of these limits.

#### tasks.daily-digest

Builds a summary of the job owner's own tasks and hands it to an `EmailSender`. It reads only the tasks of the user who submitted the job (`JobContext.ownerId()`, never a value from the payload). Soft-deleted tasks are not counted.

```json
{ "type": "tasks.daily-digest" }
```

The payload takes no fields: send `{}` or no payload. Any field, or a payload that is not an object, returns `400`.

The message body lists the number of tasks per status (`TODO`, `IN_PROGRESS`, `COMPLETED`, `CANCELLED`) and an `Overdue` line. A task is overdue when it is `TODO` or `IN_PROGRESS` and its due date has passed.

**Email.** The only `EmailSender` is `LoggingEmailSender`. It delivers nothing and logs the owner id and the length of the body, never the subject or the text. A real provider is out of scope, and users have no email address yet. Counts and message text are never logged. Delivery is at-least-once, so after a crash a user may get two digests.

#### maintenance.cleanup

Hard-deletes old data that belongs to the job owner.

```json
{ "type": "maintenance.cleanup", "payload": { "olderThanDays": 30 } }
```

| **Field** | **Rule** |
|---|---|
| `olderThanDays` | Whole number from 1 to 3650. Default 30 |
| `scope` | `OWNER` (default) or `GLOBAL` |

With `OWNER` the job deletes (a) the owner's soft-deleted tasks that were deleted more than N days ago, and (b) the attempts older than N days of the owner's finished jobs (`SUCCEEDED`, `DEAD`, `CANCELLED`, `UPSTREAM_FAILED`). It never touches another user's rows, and it keeps the attempts of a job that can still run.

`GLOBAL` does the same for every user and needs `ROLE_ADMIN`. A user without it gets `403` at submit and no job is stored. A bad payload is answered with `400` first. The role is read from the database on every request, and the worker checks the owner's role again when the job runs, so a user who lost the role before it ran gets a `DEAD` job and nothing is deleted.

Each delete is one SQL statement, so a very large backlog is removed in one go. A repeated run is harmless.

**Handler summary**

| **Type** | **Touches** | **Payload** |
|---|---|---|
| `demo.work` | Nothing (sleeps, optional Redis counters for tests) | `durationMs`, `failProbability`, `counterKey` |
| `http.webhook` | The URL the owner names, after the address checks | `url`, `method`, `headers`, `body` |
| `tasks.daily-digest` | Reads the owner's tasks | none |
| `maintenance.cleanup` | Deletes the owner's old data (all users with `GLOBAL`, admin only) | `olderThanDays`, `scope` |


---

## 📝 Example Task Request

### Create Task

```text
POST /tasks
```

```json
{
  "title": "Deploy CloudTask",
  "description": "Deploy the application on AWS EC2",
  "priority": "HIGH"
}
```

Example response:

```json
{
  "id": 1,
  "title": "Deploy CloudTask",
  "description": "Deploy the application on AWS EC2",
  "status": "TODO",
  "priority": "HIGH",
  "ownerId": 1
}
```

---

## 🔎 Pagination, Filtering & Sorting

CloudTask supports pagination and sorting:

```text
GET /tasks?page=0&size=10
```

Dynamic filtering is implemented using JPA Specifications.

Supported capabilities:

- Pagination
- Sorting
- Dynamic filtering
- Searching across multiple task fields

---

## 🧪 Testing

CloudTask uses both **unit testing** and **integration testing**.

### Unit Testing

Unit tests focus on isolated service-layer business logic using:

- JUnit 5
- Mockito
- Mocked dependencies
- Behavior-focused assertions

### Integration Testing

Integration tests verify multiple real components working together.

The integration environment includes:

```text
MockMvc
   │
   ▼
Spring Security
   │
   ▼
Controller
   │
   ▼
Service
   │
   ▼
Repository
   │
   ▼
PostgreSQL Testcontainer
```

Integration coverage includes:

- Spring application context loading
- Authentication and JWT flows
- Refresh token behavior
- Logout/token revocation
- Task ownership
- Authorization boundaries
- Collection-level task isolation
- Unauthenticated access
- Rate limiting
- Actuator health

Run the complete test suite:

```bash
./mvnw test
```

The full suite has been verified successfully.

---

## 📈 Observability

CloudTask uses **Spring Boot Actuator + Micrometer + Prometheus + Grafana**.

### Actuator

Health endpoint:

```text
http://localhost:8080/actuator/health
```

Prometheus metrics:

```text
http://localhost:8080/actuator/prometheus
```

### Prometheus

Prometheus scrapes CloudTask every 15 seconds using:

```text
app:8080/actuator/prometheus
```

Prometheus is available locally at:

```text
http://localhost:9090
```

### Grafana

Grafana reads metrics from Prometheus and provides a monitoring dashboard.

Grafana is available locally at:

```text
http://localhost:3000
```

### Dashboard Panels

The CloudTask dashboard currently includes:

| **Panel** | **Purpose** |
|---|---|
| CloudTask Availability | Detect whether the application is reachable |
| JVM Memory Usage | Monitor JVM memory consumption |
| HTTP Request Rate | Monitor incoming request traffic |
| HTTP 5xx Error Rate | Monitor server-side failures |
| HTTP Average Response Time | Monitor request latency |
| JVM Heap Usage % | Monitor heap utilization |
| Process CPU Usage % | Monitor application CPU consumption |
| JVM Live Threads | Monitor JVM thread count |

### Observability Architecture

```text
CloudTask
    │
    ▼
Spring Boot Actuator
    │
    ▼
/actuator/prometheus
    │
    ▼
Prometheus
    │
    ▼
Grafana
    │
    ▼
CloudTask Monitoring Dashboard
```

### Failure and Recovery Verification

The monitoring setup was tested by stopping and restarting the CloudTask application container.

```text
Application Running
        │
        ▼
Prometheus up = 1
        │
        ▼
Stop CloudTask
        │
        ▼
Prometheus up = 0
        │
        ▼
Restart CloudTask
        │
        ▼
Prometheus up = 1
```

This verifies that the monitoring system can detect both application failure and recovery.

### Dashboard Configuration

The exported Grafana dashboard is stored in:

```text
grafana/dashboards/cloudtask-dashboard.json
```

### Grafana Dashboard

![CloudTask Grafana Dashboard - Availability and Traffic](docs/images/cloudtask-grafana-dashboard1.png)

![CloudTask Grafana Dashboard - JVM and Application Metrics](docs/images/cloudtask-grafana-dashboard2.png)

---

## 🔄 CI/CD

### Continuous Integration

GitHub Actions runs the project's automated build and test process.

```text
Git Push
   │
   ▼
GitHub Actions CI
   │
   ▼
Maven Build + Tests
```

### Continuous Deployment

Successful CI triggers deployment for pushes to `main`.

```text
Push to main
      │
      ▼
CI succeeds
      │
      ▼
CD workflow
      │
      ▼
SSH to EC2
      │
      ▼
git fetch origin
      │
      ▼
git reset --hard origin/main
      │
      ▼
docker compose up -d --build
      │
      ▼
Wait for application startup
      │
      ▼
GET /actuator/health
      │
   ┌──┴───┐
  UP      FAIL
   │        │
   ▼        ▼
Success   Deployment fails
```

The CD workflow also collects Docker status and recent application logs when the health check fails.

---

## ☁️ AWS EC2 Deployment

CloudTask is deployed to AWS EC2 using Docker Compose.

### Deployment Flow

```text
GitHub
   │
   ▼
GitHub Actions
   │
   ▼
AWS EC2
   │
   ▼
Docker Compose
   │
   ├── CloudTask API :8080
   ├── PostgreSQL    :5432
   ├── Prometheus    :9090
   └── Grafana       :3000
```

The application is available at:

```text
http://<EC2_PUBLIC_IP>:8080
```

Swagger UI:

```text
http://<EC2_PUBLIC_IP>:8080/swagger-ui/index.html
```

The EC2 Security Group must allow the required inbound ports.

The deployment has been verified for:

- User registration
- User login
- JWT authentication
- Protected REST endpoints
- Task creation
- Task updates
- Task retrieval
- External access through the EC2 public IP
- PostgreSQL persistence after Docker restart
- Post-deployment health verification

---

## 📁 Project Structure

```text
cloud-task-api/
├── .github/
│   └── workflows/
│       ├── ci.yml
│       └── cd.yml
│
├── grafana/
│   └── dashboards/
│       └── cloudtask-dashboard.json
│
├── src/
│   ├── main/
│   │   ├── java/
│   │   │   └── com/
│   │   │       └── mkalki/
│   │   │           └── cloudtaskapi/
│   │   │               ├── audit/
│   │   │               ├── config/
│   │   │               ├── context/
│   │   │               ├── controller/
│   │   │               ├── dto/
│   │   │               ├── entity/
│   │   │               ├── exception/
│   │   │               ├── ratelimit/
│   │   │               ├── repository/
│   │   │               ├── security/
│   │   │               ├── service/
│   │   │               └── specification/
│   │   │
│   │   └── resources/
│   │       ├── application.properties
│   │       └── db/
│   │           └── migration/
│   │
│   └── test/
│
├── compose.yaml
├── Dockerfile
├── prometheus.yml
├── pom.xml
└── README.md
```

---

## 🎯 Interview Talking Points

### 1. **Why a layered architecture?**

Layer separation keeps responsibilities focused:

```text
Controller → Service → Repository → Database
```

This improves maintainability, testability, and separation of concerns.

### 2. **Why JWT?**

JWT provides stateless authentication:

- No server-side HTTP session required
- Token carries authenticated identity
- Works well for REST APIs
- Protected endpoints validate the token before access

### 3. **Why refresh tokens?**

Short-lived access tokens reduce exposure if an access token is compromised, while refresh tokens allow clients to obtain new access tokens without forcing frequent login.

CloudTask also supports refresh-token invalidation and reuse protection.

### 4. **Why Testcontainers for integration tests?**

Testcontainers allows the integration tests to run against a real PostgreSQL database rather than a mocked database.

This verifies real interactions across:

```text
Application
→ JPA
→ Hibernate
→ PostgreSQL
```

### 5. **Why meaningful integration testing instead of 100% coverage?**

The goal is to cover:

- Important application behavior
- Security boundaries
- Major success paths
- Important failure paths

Testing every possible parameter combination can increase maintenance cost without proportional value.

### 6. **Why Bucket4j for rate limiting?**

CloudTask uses a token-bucket model where each authenticated user gets a bucket keyed by user ID.

```text
User ID
   ↓
Bucket
   ↓
Token available → request allowed
No token       → 429
```

The production configuration currently allows 100 tokens with a 100-token refill over one minute.

### 7. **Why Prometheus and Grafana?**

Prometheus collects and stores numerical application metrics.

Grafana queries Prometheus and turns those metrics into dashboards.

```text
Application
   ↓
Actuator / Micrometer
   ↓
Prometheus
   ↓
Grafana
```

### 8. **Why health checks in CI/CD?**

A successful Docker startup does not necessarily mean the application is ready to serve traffic.

The CD workflow therefore verifies:

```text
Container Started
      ↓
Application Started
      ↓
/actuator/health
      ↓
Deployment Success
```

---

## 🚀 Future Enhancements

CloudTask v3 evolves the API into a distributed job orchestrator, delivered one feature at a time:

| **Feature** | **Scope** |
|---|---|
| F0 | Redis infrastructure, role profiles, shared Testcontainers setup |
| F1 | Job domain and submission API |
| F2 | Redis scheduler: delayed and priority jobs, reconciler |
| F3 | Worker runtime: atomic claim, leases, built-in handlers |
| F4 | Retries with backoff, dead-letter queue, crash recovery (done, see "Reliability") |
| F5 | Workflows (DAGs) |
| F6 | Real-time dashboard (WebSocket) |
| F7 | Observability: job metrics and Grafana panels |
| F8 | Scaling, chaos and load tests |
| F9 | Recurring (cron) jobs |
| F10 | Hardening and EC2 deploy |
| F11 | Docs and interview pack |

---

## 📝 License

CloudTask is currently an educational and portfolio-oriented backend project.

---

## 👤 Author

**Mohan R**
