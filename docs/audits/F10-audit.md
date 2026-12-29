# F10 audit: hardening and deploy

- **Scope:** F10 as it is on `origin/feat/F10-hardening-deploy` at `844b73d` (7 commits on top of `main` at `671e1ec`:
  `9719829`, `905bce0`, `3f7b9d3`, `3d30e6f`, `1137284`, `dc5e93c`, `844b73d`), checked against AGENTS.md golden rules
  and PRD §6 F10 (FR-10.1 to FR-10.5 and the AC).
- **Files read:** `.github/workflows/cd.yml`, `compose.yaml`, `compose.prod.yaml`, `Dockerfile`,
  `deploy/nginx/cloudtask.dev.conf`, `scripts/smoke/e2e.sh`, `scripts/smoke/port-scan.sh`,
  `requestlimit/*`, `ScheduleController`, `SecurityConfig`, `RateLimitFilter`, `AdminWorkerController/Service`,
  `RequestContextProvider` (IP lookup), `application.properties` (main and test), the six new test classes, ADR 013,
  the README diff, INTERVIEW_QA K9, K10, P1, P2, P6, P7.
- **Also run:** `docker compose -f compose.yaml -f compose.prod.yaml config` (Compose v5.8.1) to see the merged
  result, not just the override text; `scripts/smoke/e2e.sh` against a stub API in Git Bash (see F10-A1).
- **Severity:** P0 = data loss, security hole or broken deploy/acceptance now. P1 = wrong behavior when it matters, or a
  documented claim that is false. P2 = edge case, documentation, or a cost that only shows at scale.
- **Not checked:** the live EC2 host (down during the audit). Nothing here was verified against the real security group,
  the real Nginx site or the real instance size.

## Findings

| Id | Severity | Finding | Status |
|---|---|---|---|
| F10-A1 | **P0** | `scripts/smoke/e2e.sh` fails on every run: `request` was called inside `$(...)`, so its `STATUS` was set in a subshell and lost. The login check saw register's `201` and stopped with `login answered 201`. The script is the F10 acceptance check, and with `RUN_SMOKE=true` every deploy would fail | **Fixed** (`a8af7a2`, `SmokeScriptTest`) |
| F10-A2 | P1 | No rate limit on `/api/v1/auth/login`, and F10 adds a permanent `ADMIN` account (`CD_ADMIN_*`) that is reachable from the internet through Nginx. Its only protection is password length | Open |
| F10-A3 | P1 | The deploy has no rollback. A failed health or heartbeat check leaves the new, broken containers running (the old ones are already gone) | Open (known, INTERVIEW_QA P2) |
| F10-A4 | P1 | Sizing assumes a t3.medium (4 GiB). The instance type is not recorded (ADR 013 says so). On a t3.small or a free-tier t2/t3.micro, the 2,400 MiB of limits do not fit and the kernel OOM-kills containers | Open, owner action |
| F10-A5 | P1 | INTERVIEW_QA P7 says "Port 8080 (the API) ... in the security group" and K10 says "there is no HTTPS". Both are false after F10: only 22/80/443 are open and Nginx terminates HTTPS | Fixed (docs) |
| F10-A6 | P1 | The CD admin password is on the `curl` command line (`--data "$login_body"`), so any user of the EC2 host can read it in `ps` while curl runs | Open |
| F10-A7 | P2 | `server.forward-headers-strategy=native` trusts `X-Forwarded-For` from **any** private address, not just Nginx. Any container on the Compose network or host in the VPC can set the audit-log IP to any value | Open |
| F10-A8 | P2 | `DeployConfigFilesTest` checks the override as text with regexes. It never checks the merged result, so a base-file change (for example Grafana `3000:3000` without `127.0.0.1`) is not caught | Open |
| F10-A9 | P2 | `ForwardedHeadersHttpIntegrationTest` tests only the trusted path and only the scheme. Nothing tests that the client IP reaches the audit log, or that an untrusted source is ignored | Open |
| F10-A10 | P2 | The smoke test requires `attempt == 1` for every job. At-least-once delivery allows a second attempt after a lease loss, for example when workers are recreated during the deploy that runs the smoke test, so the check can fail without a real fault | Open |
| F10-A11 | P2 | Every smoke run creates a `smoke-*` user and a refresh token, and every CD run creates a refresh token for the CD admin. None are removed. The script header says "nothing else is left behind" (`e2e.sh:11`) | Open |
| F10-A12 | P2 | Redis has `appendonly yes`, `maxmemory 64mb` and a 128 MiB container limit. An AOF rewrite forks, and copy-on-write under write load can push it over 128 MiB, so the container is OOM-killed | Open |
| F10-A13 | P2 | `max_connections=60` holds for 2 workers (3 x 10 Hikari connections). With `WORKER_REPLICAS=5`, 6 x 10 = 60 leaves no room for `psql` | Documented in a comment only |
| F10-A14 | P2 | `port-scan.sh:13` says "every listener except 8080 and 22", but the README and line 7 say 22/80/443. It also interpolates `$HOST` into `bash -c`, and with no `timeout` binary (macOS) every port reads as closed | Open |
| F10-A15 | P2 | Process: AGENTS.md §4 says "work directly on main, no feature branches", but F10 was built and pushed on `feat/F10-hardening-deploy`. This audit is on `fix/F10-audit` because the owner asked for that | Note |
| F10-A16 | P2 | FR-10.2 asks for WebSocket auth tests. `HardeningSecurityIntegrationTest` points to the F6 tests (`RealtimeIntegrationTest`, `WebSocketHardeningIntegrationTest`) instead of adding any. That is acceptable, since they exist and pass, but it is a reference, not new coverage | Note |

---

## 1. Golden-rule violations

No architectural invariant (rules 1 to 5, 8, 9, 12) is touched: F10 changes no state transitions, Redis scripts or
queue code. Checked items:

| Rule | Result |
|---|---|
| 6, do not break v1 | Held. `forward-headers-strategy=native` (`application.properties:80`) changes what `getRemoteAddr()` returns for v1 audit rows (the client IP behind Nginx instead of the proxy's). That is intended, and only private-address sources are trusted (see F10-A7). The full suite, including `AuthIntegrationTest`, `TaskIntegrationTest` and `RateLimitIntegrationTest`, passes |
| 7, no edits to merged migrations | Held. No migration in F10 |
| 10, no heavy dependencies | Held. No `pom.xml` change; Nginx runs on the host, not in the image |
| 11, no secrets committed | Held. `CD_ADMIN_*`, `EC2_*` and `GRAFANA_ADMIN_PASSWORD` are secrets or `.env` values. `cloudtask.dev` is a public domain, not an IP. The CD script never echoes the password, but see F10-A6 for `ps` |
| 13, no stubs and no fake success | **Violated in effect by F10-A1.** The acceptance script could never pass, so "smoke script verifies completion end-to-end" was claimed but had never been run green |
| §4 git workflow | F10-A15 |

## 2. Race conditions and failure windows

F10 adds no job-state code. The multi-step operations are the deploy and the smoke test.

### CD deploy (`.github/workflows/cd.yml`)

| Process dies or a step fails after... | State left behind | Recovery |
|---|---|---|
| `git reset --hard origin/main` (line 52) | Host checkout at the new commit, old containers still running the old image and the old compose config | The next deploy. Manual `docker compose` commands on the host now read the new files, while the running containers come from the old ones |
| `docker compose config` fails | Same as above; nothing restarted | Fix the `.env` or upgrade Compose. Safe |
| `docker system prune -af` (line 59) | The old image is deleted while its containers still run. If the build fails next, a container restart has no image to fall back on | None automatic. A failed build after prune leaves no rollback image (F10-A3) |
| Build fails 3 times | Old containers running, old image gone | Fix and redeploy |
| `docker compose up` (line 101), app recreated | Flyway runs on app start. Workers are recreated; a running job is abandoned after `stop_grace_period` (60 s) and recovered by the reaper after its lease (30 s). At-least-once holds; the job can run twice | Automatic (reaper, fencing) |
| Health, worker or heartbeat check fails | **New containers stay up**, the old ones are gone, CD is red | Manual. No rollback (F10-A3) |
| SSH session drops mid-script | Anything above; the `if: failure()` step prints the logs | Manual |
| Smoke test (`RUN_SMOKE=true`) fails midway | One `smoke-*` user, up to 4 jobs, possibly RUNNING; they finish or are reaped | Harmless, F10-A11 |
| A migration that breaks the old code is applied, then a later check fails | The old code can no longer run against the schema, so "redeploy the previous commit" is not a real rollback | Write migrations as expand-then-contract (no such migration in F10) |

### Smoke test (`scripts/smoke/e2e.sh`)

- Steps: register, then login, then submit, then poll, then read jobs. A crash at any step leaves only a user and that
  user's own jobs. No shared state is touched, and the random username means two runs at once cannot collide.
- The order check compares `finishedAt(a) <= startedAt(b,c)` and `max(finishedAt(b,c)) <= startedAt(d)`. Those
  timestamps come from the attempt that won. After a retry, `startedAt` is the last attempt, so the check still holds.
  The `attempt == 1` check (`e2e.sh:93`) is what can fail spuriously (F10-A10).

### Heartbeat check

- The heartbeat key is display-only (ADR 005). The check proves that one worker reached Redis in the last 15 s. It does
  not prove that the worker claims jobs. Only the smoke test proves that, and it is optional.

## 3. Tests

### Missing for acceptance criteria

| PRD item | Status |
|---|---|
| AC "deployed to EC2; smoke script submits a workflow and verifies completion" | **Not met.** EC2 is down, and until `a8af7a2` the script could not pass anywhere (F10-A1). `SmokeScriptTest` now runs the real script against a stub API: one pass case and two failure cases (wrong dependency order, workflow FAILED). The 3 tests fail on `844b73d` and pass on `a8af7a2` |
| FR-10.3 "Postgres/Redis/Prometheus not exposed publicly" | Text checks only (F10-A8). Merged config checked by hand in this audit: published ports are `127.0.0.1:8080`, `127.0.0.1:8081` and `127.0.0.1:3000` only. Correct |
| FR-10.3 "resource-sized deploy" | Limits and `-Xmx` are set and text-tested. Never measured on the real instance (F10-A4) |
| FR-10.4 "CD verifies Redis and one live worker" | Present in the script. Tested only by `contains(...)` on `cd.yml`; the bash logic never runs in CI |
| FR-10.2 "WebSocket auth" | Existing F6 tests (F10-A16) |
| FR-10.2 "no payload in logs/events" | Good: `HardeningLeakIntegrationTest` runs a real worker with DEBUG logging and checks logs, Pub/Sub, audit rows, attempt rows and admin bodies |
| FR-10.5 Nginx + HTTPS (optional) | Reference config only; no automated check |

### Weak tests

- `DeployConfigFilesTest` (F10-A8): regex on text. `service()` stops at the next line that looks like `  name:`, so a
  nested key at two-space indentation would cut a block short. It cannot see the effect of `!reset`/`!override`.
  Better: in CI, run `docker compose -f compose.yaml -f compose.prod.yaml config --format json` and assert on the JSON.
- `ForwardedHeadersHttpIntegrationTest` (F10-A9): covers the scheme, not the client IP, and not the untrusted case.
- `HardeningLeakIntegrationTest` uses `await().until(() -> !events.isEmpty())`. It passes as soon as **one** event
  arrives, so later events (cancel, schedule) may not have arrived when the "no secret" assertion runs. Waiting for a
  known final event would close that gap.
- `HardeningSecurityIntegrationTest` sets `status = 'DEAD'` with raw SQL. That is fine for an RBAC test, but it bypasses
  the state machine, so it does not prove a really dead job looks the same.
- No `Thread.sleep` in the new Java tests. `SmokeScriptTest` waits on processes with a timeout, not a sleep. The
  `sleep 1`/`sleep 5` calls in the shell scripts are polling loops with a deadline, which is acceptable there.

## 4. Security

- **F10-A2 (P1) login brute force.** `RateLimitFilter` skips `/api/v1/auth/` and is keyed by user ID, so it cannot
  protect login. Before F10 the worst case was a stolen user account. Now one guessed password gives `ADMIN` (DLQ
  retry and delete, every user's dead jobs). Mitigations, cheapest first: a 40+ character random password (README says
  "long random", make it a rule), an Nginx `limit_req` zone on `location = /api/v1/auth/login`, then an app-side limit.
- **F10-A6 (P1) password in `ps`.** `cd.yml:159` passes the JSON body as an argument. Use
  `printf '%s' "$login_body" | curl ... --data @-` so it travels over stdin.
- **F10-A7 (P2) trusted proxies.** Tomcat's default `internal-proxies` covers 10/8, 172.16/12, 192.168/16, 169.254/16
  and 127/8. In production 8080 is bound to loopback, so internet clients can only arrive through Nginx, whose
  `$proxy_add_x_forwarded_for` appends the real address, and Tomcat picks the right-most untrusted entry. Correct.
  But any container on the Compose network (a compromised worker, for example) can forge the audit IP. Setting
  `server.tomcat.remoteip.internal-proxies` to the Docker gateway only would close it.
- **Grafana:** `${GRAFANA_ADMIN_PASSWORD:?...}` fails `docker compose config`, so a missing password stops the deploy.
  Sign-up and anonymous access are off, and the port is loopback only. Good.
- **Actuator:** `/actuator/health` and `/actuator/prometheus` are `permitAll`, but they are served on 8081, which is
  bound to loopback in both compose files. Good. In a non-Compose run (`mvn spring-boot:run`) they would share 8080
  and be public; that is pre-existing.
- **Leaks:** no payload in logs, events, audit or admin views (tested). The CD script does not echo the token. The
  login JSON is built by Python, so quotes in the password cannot inject JSON.
- **Injection:** none in the Java changes. `port-scan.sh` interpolates its own argument into `bash -c` (F10-A14). Only
  the operator runs it, so the risk is low.
- **SSRF:** submit-time checks through all three entry points are tested. Connect-time DNS checks are older tests.

## 5. Performance traps

- No new queries, scans or keys in F10.
- **Redis memory (F10-A12):** `noeviction` is the right policy for queues. Make sure the real data fits: 64 MB is
  roughly several hundred thousand queue entries, but AOF rewrite and fork overhead come on top, inside the same
  128 MiB limit.
- **Heap ratios:** the app has `-Xmx384m` in 640 MiB and the worker `-Xmx256m` in 448 MiB. That leaves about 190 to
  250 MiB for metaspace (Spring Boot with Hibernate needs about 100 to 150 MB), thread stacks (worker concurrency 4,
  Tomcat 200 max threads at 1 MB each when busy) and direct buffers (Lettuce, Netty). The app is the tight one under
  a burst of requests. Measure RSS under the F8 load before trusting it.
- **CD polling:** every heartbeat poll writes an `ADMIN_WORKERS_VIEWED` audit row. That is at most 12 rows per deploy;
  harmless.
- **Smoke users (F10-A11):** they grow `users` and `refresh_tokens` by one row each per deploy. Negligible, but it is
  litter.

## 6. What the owner will struggle to explain

1. **Why `STATUS` vanished in `e2e.sh`** (F10-A1). `$(...)` runs a subshell. Variables set inside it do not exist in
   the parent shell. The fix makes `request` set two globals and never be called inside `$(...)`.
2. **`ports: !reset []` versus `ports: !override`.** Compose merges lists by appending them. `!reset` clears the base
   list and `!override` replaces it. Without one of them, the override would *add* `127.0.0.1:8080`, and the base's
   `0.0.0.0:8080` would stay. Both need Compose 2.24.4 or newer, which is why the deploy runs `docker compose config`
   first.
3. **How `RemoteIpValve` picks the client IP.** It walks `X-Forwarded-For` from right to left and skips trusted
   (private) addresses. The first untrusted address is the client. Why that is safe behind Nginx and unsafe from a
   private peer (F10-A7).
4. **Why `noeviction` and not `allkeys-lru`.** Eviction would silently delete queue entries. The reconciler would bring
   them back from Postgres (rule 1), but only after up to `reconcile-interval`, and a delay nobody can see is worse than
   a loud write error.
5. **Why the heartbeat check is not a correctness signal** (ADR 005). It proves liveness for display. Recovery uses
   leases in Postgres, never the heartbeat.
6. **Why `-Xmx` is about 60% of `mem_limit`.** The container limit covers the whole process (heap, metaspace, stacks,
   direct buffers, GC structures). A heap equal to the limit means the kernel OOM-kills the process before the JVM
   ever throws `OutOfMemoryError`. `ExitOnOutOfMemoryError` makes a heap OOM a clean restart instead of a sick JVM.

## Fix applied (P0)

- `a8af7a2 fix(smoke): keep HTTP status out of a subshell in e2e.sh, add test`
  - `scripts/smoke/e2e.sh`: `request` now sets the globals `STATUS` and `REPLY` and prints nothing. Every caller reads
    `$REPLY` after the call instead of capturing the output in `$(...)`.
  - `src/test/java/com/mkalki/cloudtaskapi/config/SmokeScriptTest.java`: starts a JDK `HttpServer` stub of the five
    endpoints the script uses and runs the real script with bash (Git Bash on Windows; it skips if no bash with curl
    and python is found). Cases: success, a job started before its dependency finished, and a FAILED workflow.
  - Before the fix, all 3 tests failed with `SMOKE FAILED: login answered 201`. After the fix, all 3 pass.
- CI (`ubuntu-latest`) has bash, curl and python3, so the test runs there instead of skipping.
