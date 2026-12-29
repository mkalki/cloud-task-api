# ADR 013: Production Compose override and a deploy check that proves a worker is running

- **Status:** Accepted
- **Date:** 2027-01-25
- **Feature:** F10 (PRD FR-10.3, FR-10.4)

## Context
Before F10 the EC2 host ran the same `compose.yaml` as a laptop. That file publishes PostgreSQL (5432) and Prometheus
(9090) on loopback for local tools, gives Grafana an `admin` fallback password, sets no memory limit on PostgreSQL,
Redis, Prometheus or Grafana, keeps container logs forever and prints every SQL statement. The CD health check only
proved that the app answered `/actuator/health` and that one worker container was healthy. Neither showed that a
worker was actually claiming jobs.

The instance type is not recorded anywhere in the repository. Sizing needs an assumption.

## Decision
1. **A separate override file, `compose.prod.yaml`, applied with `COMPOSE_FILE=compose.yaml:compose.prod.yaml`.** It
   removes the PostgreSQL and Prometheus ports (`ports: !reset []`), sets a memory limit on every service with a JVM heap
   of about 60% of the container limit, restart policies, log rotation, Redis `maxmemory 64mb` with `noeviction`,
   Prometheus retention, and makes `GRAFANA_ADMIN_PASSWORD` required (`${...:?}`).
2. **Sized for a t3.medium (2 vCPU, 4 GiB).** The limits add up to 2,400 MiB, with two workers by default
   (`WORKER_REPLICAS`).
3. **The CD check proves the whole path.** `/actuator/health` must be UP with its `db` and `redis` components UP; every
   worker container must be healthy; and `GET /api/v1/admin/workers`, called with a dedicated admin account, must list
   at least one heartbeat. The account is stored as two GitHub secrets (user name and password), and the workflow logs
   in on every deploy.
4. **An optional end-to-end smoke test** (`scripts/smoke/e2e.sh`, enabled by the repository variable `RUN_SMOKE`).

## Alternatives considered
- **Profiles inside `compose.yaml` (`profiles:` key).** Compose profiles choose which services start, not how a service
  is configured, so they cannot remove a port or change a memory limit.
- **Edit `compose.yaml` itself for production.** It would take local tools (psql on 5432, Prometheus on 9090) away from
  every developer, and the chaos harness builds on `compose.yaml`.
- **Store an admin JWT as the secret** (what the F10 prompt suggested). Access tokens expire after one hour
  (`jwt.expiration`), so the secret would be stale on the next deploy. A long-lived token would need a second signing
  path. Storing credentials and logging in costs one request.
- **Check `workers_active` in Prometheus.** Prometheus has no published port on the server, and the metric is cached for
  5 s and only recorded by the scheduler role. The admin endpoint reads the heartbeat keys directly.
- **Redis `allkeys-lru`.** It would evict queue entries silently when memory is full. Redis is disposable (the reconciler
  rebuilds it from PostgreSQL), but a quiet loss would only be noticed at the next reconcile. `noeviction` makes writes
  fail at once and loudly.

## Consequences
- Docker Compose 2.24.4 or newer is required on the host (for `!reset`). The deploy runs `docker compose config` first and
  stops with a clear message if the files do not load.
- A t3.small (2 GiB) does not fit: even with one worker the limits add up to 1,952 MiB.
- A missing `GRAFANA_ADMIN_PASSWORD` in `.env` on the host stops the deploy. This is intended.
- Every deploy logs in as the CD admin, which adds one `USER_LOGIN` audit row per deploy. With `RUN_SMOKE=true`, every
  deploy also creates one `smoke-*` user and four finished jobs.
- HTTPS is terminated by Nginx on https://cloudtask.dev, set up on the host outside this repository. The app trusts
  `X-Forwarded-For` and `X-Forwarded-Proto` from private and loopback addresses only
  (`server.forward-headers-strategy=native`).
