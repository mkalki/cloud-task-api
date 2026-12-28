# Benchmarks

Measured on 28 December 2026 on the laptop below, with the scripts in `scripts/load/`. Every number comes from
`target/load/f8.csv` (not committed) or from the first matrix further down. These are measurements of one setup, not
capacity claims. They will be measured again at the end of the project.

## Hardware

| Item | Value |
|---|---|
| Host | Windows 11 Home laptop |
| CPU | Intel Core i5-11300H, 4 cores / 8 threads, 3.1 GHz base |
| RAM | 8 GB (7.8 GB usable) |
| Disk | Samsung NVMe SSD (MZALQ512HBLU) |
| Docker | Docker Desktop, engine 29.10.2. WSL2 VM limited to 6 CPUs and 6 GB (`.wslconfig`), 2 GB swap |
| Load generator | Python 3.12 (`scripts/load/client.py`), on the same host |

## Settings

| Setting | Value |
|---|---|
| Job | `demo.work` with `durationMs` 50 (sleeps 50 ms, never fails) |
| Worker | `cloudtask.worker.concurrency` 4, `poll-min-ms` 200, `poll-max-ms` 1000, `lease-ms` 30000 |
| Scheduler | one container, `poll-interval` 1 s, `promote-batch-size` 100, reaper 5 s, reconcile 60 s |
| Containers | app (api) `-Xmx384m`, scheduler and each worker `-Xmx256m` |
| PostgreSQL | 18, default settings, `synchronous_commit=on`, plus `track_io_timing` and `track_wal_io_timing` for the probes |
| Harness | `scripts/compose.harness.yaml`: separate Compose project, rate limit and active-job limit raised, SQL logging off |

## Method

`bash scripts/load/run.sh`, one fresh stack (empty volumes) per run:

1. Start PostgreSQL, Redis, the api container, one scheduler container and N workers, and wait until all are healthy.
2. Warm up with 300 jobs and wait until they finish.
3. Submit the measured jobs from 16 client threads, spread over 10 users. Three modes:
   - burst: as fast as the threads allow, so submitting and running happen at the same time;
   - drain (`DELAY=90`): every job gets the same `runAt`, 90 s ahead, so all of them wait in `jobs:scheduled`
     until the submits are done and the run measures only the processing rate;
   - fixed rate (`RATE=20`): one submit every 50 ms, below saturation.
4. Wait until every job is terminal.

During steps 3 and 4 one loop inside the PostgreSQL container and one inside the Redis container sample once a
second, and one streaming `docker stats` records CPU and memory. Before the suite, a 1-worker burst with the samplers
off (`PROBES=0`) gave 45.2 jobs/s against 46.5 with them, so they do not change the result much.

The full suite is `scripts/load/f8-suite.sh`. Medians of repeated runs come from `scripts/load/median.py`.

## Definitions

| Column | Meaning |
|---|---|
| submit p50/p95/p99 | Time of one `POST /api/v1/jobs` as the client sees it, nearest-rank percentile |
| e2e p50/p95/p99 | `finished_at` minus the moment the job became runnable (`created_at`, or `run_at` in a drain run), from PostgreSQL. In burst and drain runs this is mostly time spent waiting in the backlog |
| jobs/s | Measured jobs divided by the time from the first moment a job became runnable to the last `finished_at` |
| promote ms/job | From the scheduler log: time between consecutive `job queued` lines inside one promote run |
| WAL fsyncs/job, fsync ms | From `pg_stat_io` (object `wal`): fsync calls per job and the average time of one |
| scheduled / ready / processing | Average sizes of the three Redis sorted sets while jobs were in flight |
| CPU avg/peak | `docker stats` percent of one core (100 = one core busy). For workers it is the sum over the replicas. The Docker VM has 6 cores, so 600 is everything |
| stranded jobs | Sum of `queuedRestored` in the reconciler's log lines: QUEUED rows that were in no Redis queue and waited for the reconciler (see "A race found by the load test") |

## Results

All runs: `demo.work` 50 ms, 4 threads per worker, one scheduler, `synchronous_commit=on`, unless the row says
otherwise. Every run had 0 jobs not succeeded and 0 stranded jobs.

### Burst: median of 3 runs (range in brackets)

| Workers | Jobs | Jobs/s | e2e p50 s | e2e p95 s | e2e p99 s | Submit p99 ms |
|---|---|---|---|---|---|---|
| 1 | 1000 | 47.0 (46.8-48.8) | 7.98 | 11.91 | 12.21 | 319 |
| 2 | 1000 | 46.7 (45.2-49.9) | 7.60 | 12.29 | 12.38 | 430 |
| 3 | 1000 | 46.9 (46.6-47.0) | 7.51 | 11.17 | 11.45 | 588 |
| 1 | 5000 | 55.3 (55.3-55.4) | 33.08 | 52.88 | 54.61 | 274 |
| 2 | 5000 | 55.6 (54.9-55.9) | 33.67 | 49.44 | 51.22 | 366 |
| 3 | 5000 | 53.0 (52.6-54.3) | 32.46 | 48.80 | 51.14 | 507 |

5 workers, 5000 jobs, one run: 50.4 jobs/s, e2e 34.69 / 53.14 / 54.71 s, submit p99 694 ms. The Docker VM had at
least 2.1 GB of available memory during that run, so memory was not the limit. Burst runs with 10000 jobs and 5
workers at 1000 jobs were not repeated after the fix (see the first matrix).

### Drain: processing speed alone (5000 jobs, one run each)

| Workers | Schedulers | Jobs/s | e2e p50 / p95 / p99 s | promote ms/job | WAL fsyncs/job | scheduled / ready / processing avg |
|---|---|---|---|---|---|---|
| 1 | 1 | 62.2 | 42.5 / 76.6 / 79.6 | 5.1 | 3.91 | 3500 / 41 / 2 |
| 3 | 1 | 58.5 | 46.6 / 82.0 / 84.7 | 6.1 | 3.67 | 3460 / 21 / 3 |
| 3 | 2 | 85.3 | 34.1 / 56.2 / 58.2 | not valid (two logs mixed) | 3.45 | 3710 / 40 / 5 |
| 3 | 1, EXPERIMENT `synchronous_commit=off` | 64.2 | 41.0 / 73.5 / 76.2 | 4.8 | 0.09 | 3551 / 21 / 3 |

The `synchronous_commit=off` row is an experiment in the harness only. With it a crash can lose the last commits;
it must never be used in production.

### Below saturation: 20 submits per second, 1000 jobs

| Workers | Jobs/s | e2e p50 / p95 / p99 s | Submit p50 / p99 ms |
|---|---|---|---|
| 1 | 19.3 | 1.17 / 1.81 / 1.91 | 13.2 / 43.8 |
| 3 | 19.8 | 1.14 / 1.76 / 1.89 | 13.3 / 101.3 |

This is the per-job latency when nothing queues up: about 1 to 2 s from submit to finish for a job that works for
50 ms. Most of it is waiting for the next promote run (1 s `poll-interval`) and for the worker's next poll
(`poll-min-ms` 200 ms). The saturated runs above measure queueing, not this.

## Why throughput stops at about 50 jobs/s

The scheduler's promote loop. It moves jobs from `jobs:scheduled` to `jobs:ready` in rounds of 100: one Redis
call for the batch, then one database transaction per job, then a 1 s wait before the next round. Every job passes
through it, so adding workers does not make it faster.

- Burst throughput was the same with 1, 2 and 3 workers (46.7 to 47.0 jobs/s at 1000 jobs, 53.0 to 55.6 at 5000)
  and 50.4 with 5.
- The loop's own speed predicts the number. The scheduler log shows 4.8 to 6.1 ms per job in the drain runs, so a
  round of 100 takes 0.5 to 0.6 s and, with the 1 s wait, 1.5 to 1.6 s: 62 to 66 jobs/s predicted, 58.5 to 62.2
  measured. In the burst repeats it is 6.6 to 9.5 ms per job: 51 to 59 predicted, 53 to 56 measured.
- In the drain runs `jobs:scheduled` held about 3500 jobs on average while `jobs:ready` held 21 to 41. The workers
  were waiting for the promoter, not the other way round.
- A second scheduler container raised drain throughput from 58.5 to 85.3 jobs/s (one run each). It is less than
  double, because both containers, the database and the workers share the same laptop CPUs.
- PostgreSQL disk flushes are not the limit. With `synchronous_commit=off` the WAL fsyncs per job fell from 3.67 to
  0.09, and throughput went from 58.5 to 64.2 jobs/s. That is one run each, and the three burst repeats differ by up
  to 3% from each other, so I read it as at most a small effect. Each job still costs about 9 commits and about 3.7
  fsyncs of 1.4 to 2.1 ms each in the normal runs.
- PostgreSQL was not busy: on average fewer than one client backend was active at any sample, and when one was, it
  was mostly in `IO:WalSync` or `LWLock:WALWrite`. Redis used 6 to 9% of one core.
- CPU was not exhausted either. In a 3-worker burst the containers averaged about 3.7 of the 6 cores of the Docker
  VM, with higher peaks, and the load generator runs on the same laptop outside the VM.

What I did not establish is which part of the 5 to 10 ms per promoted job is CPU in the scheduler JVM and which is
waiting on round trips to PostgreSQL and Redis. A per-thread sample of the scheduler during an earlier (pre-fix)
drain showed the JIT compiler thread and the three timer threads busy, which fits CPU, but I did not profile it.

A single worker already keeps up with the promoter. Before the fix, 1 worker with 4, 8 and 16 threads gave 46.5, 47.0
and 29.1 jobs/s in burst mode, and `jobs:processing` held only 3 to 7 jobs in all three. The worker has one poll
thread that claims one job at a time, so more threads do not raise its claim rate. The 16-thread run was also on a
busier host (submits at 44/s instead of 84/s), so it is not a reliable comparison.

### What would raise it (not done)

- Promote a whole batch in one statement (`UPDATE ... WHERE id = ANY(?) AND status = 'PENDING'`) and read the events
  in one query, instead of one transaction per job.
- Start the next promote run at once when the last one was full, instead of always waiting `poll-interval`.
- Run more scheduler containers. The Lua promote is atomic, so they split the work (85.3 jobs/s with two).
- Let a worker's poll thread claim several jobs per round trip when it has several free threads.

## A race found by the load test

The reconciler's log lines (`reconciled queues: ... queuedRestored=N`) showed QUEUED jobs that were in no Redis queue.
The cause:

1. `promote_due.lua` moves the whole batch from `jobs:scheduled` to `jobs:ready` at once.
2. The promoter then makes the rows QUEUED one at a time, about 5 to 10 ms each, so the last row of a batch of 100
   changes up to about 1 s later.
3. A worker with a free thread claims a job from `jobs:ready` in that time. Its conditional `QUEUED -> RUNNING`
   update finds the row still PENDING, so it drops the job from Redis (`Worker.runClaimed`, which expected only
   cancelled jobs there).
4. The promoter's update then makes the row QUEUED, but the job is in no Redis queue. Only the reconciler, every
   60 s, puts it back.

No job was lost and none ran twice: PostgreSQL stayed the source of truth and the reconciler repaired every case,
which is why all chaos scenarios passed. The cost was latency, up to 60 s for the affected jobs. Before the fix, runs
of 5000 jobs had 13 to 773 stranded jobs (up to 15%).

Fix (`JobPromoter.restoreDroppedClaims`): after each run, the promoter reads the jobs it made QUEUED that are still
QUEUED (one query) and offers each to `enqueue_ready.lua`, which adds it only if it is neither in `jobs:ready` nor in
`jobs:processing`. A dropped job is back in `jobs:ready` at the end of the same promote run. Regression test:
`PromoteClaimRaceIntegrationTest` simulates the early claim inside the promoter's update and checks that the job is in
`jobs:ready` afterwards.

Evidence from the scheduler logs of the 25 runs after the fix: 0 stranded jobs in every run. The promoter put dropped
jobs back itself in 19 of the 25 runs, up to 1879 of 5000 jobs (5 workers, burst), so the race affects a large share
of jobs when workers are idle. The 1-worker runs hardly hit it (0 to 3 jobs), because that worker always had a
backlog.

The drain throughput of 1 and 3 workers went from 33.8 and 32.5 jobs/s before the fix to 62.2 and 58.5 after. I
cannot credit all of that to the fix: the laptop also had more free memory for the second set (3.1 GB against
1.4 GB) and the client submitted about 3 times faster. What the logs do show is that the stranded jobs and their
delay are gone.

A worker that drops its claim only after the promoter's re-check (it would have to stall for the rest of the batch)
would still wait for the reconciler.

## First matrix (one run each, before the fixes)

Run by the owner with `bash scripts/load/run.sh` before the probes existed, with the old client and the old promoter.
The submit column is distorted by the client bug below. Jobs/s and e2e are measured in PostgreSQL and are not, but
they include the stranded-jobs effect. All 12 runs had 0 jobs not succeeded. These are the only runs with 10000 jobs.

| Workers | Jobs | Submit/s | e2e p50 s | e2e p95 s | e2e p99 s | Jobs/s |
|---|---|---|---|---|---|---|
| 1 | 1000 | 87.7 | 8.50 | 11.94 | 12.35 | 45.9 |
| 1 | 5000 | 113.9 | 30.92 | 49.05 | 50.39 | 54.6 |
| 1 | 10000 | 133.9 | 60.54 | 100.18 | 104.48 | 56.7 |
| 2 | 1000 | 81.5 | 7.60 | 11.66 | 11.75 | 45.9 |
| 2 | 5000 | 97.9 | 29.79 | 55.44 | 72.28 | 50.1 |
| 2 | 10000 | 122.9 | 53.08 | 84.81 | 100.68 | 61.5 |
| 3 | 1000 | 83.7 | 7.04 | 10.45 | 12.20 | 45.2 |
| 3 | 5000 | 101.0 | 31.95 | 56.73 | 73.22 | 53.4 |
| 3 | 10000 | 87.0 | 48.01 | 75.93 | 96.80 | 53.4 |
| 5 | 1000 | 79.5 | 10.25 | 52.28 | 52.85 | 18.2 |
| 5 | 5000 | 105.4 | 38.42 | 52.34 | 82.24 | 43.3 |
| 5 | 10000 | 109.0 | 69.35 | 89.55 | 126.90 | 56.1 |

The 5-worker, 1000-job run (18.2 jobs/s, e2e p95 52 s) is far below the others. It ran when the laptop had about
1.4 GB of free memory, and stranded jobs waiting for the reconciler fit the long tail, but I did not isolate the
cause. It was not repeated.

## The 2 s submit p99 was a load-generator bug

The first matrix showed a submit p99 of 2.06 to 2.13 s in every run, at any load. It came from the client, not from
the API:

- The client connected to `localhost`. On this Windows host `localhost` resolves to `::1` first, the harness
  publishes the port on `127.0.0.1` only, and every new connection waited for the IPv6 attempt to fail.
  Measured: 2027 to 2071 ms per connect to `localhost:18080`, 0.5 to 12 ms to `127.0.0.1:18080`.
- Tomcat closes a kept-alive connection after 100 requests, so a run opens 16 + N/100 connections: 2.6% of the
  submits at N = 1000 and 1.2% at N = 10000. That is always more than 1%, so the p99 always landed on a reconnect.
- The API logs of the runs have no Redis timeout and no failed enqueue, and the client never got a 429 (it stops
  on any status other than 201).

Fix: the client uses `127.0.0.1` and reports how many submits opened a connection and how many took over 1 s.
After the fix, 24 of the 25 runs had no submit over 1 s (the 5-worker run had 20).

Before the fix, in each burst run I inspected, every client thread stalled together once, for 0.8 to 2.6 s. It was
not a PostgreSQL checkpoint and not a reconnect. A JVM garbage collection in the api container is a candidate; it
was not checked, and the stall was not seen in the later runs.

## Caveats

- One Windows laptop. The api, scheduler, workers, PostgreSQL, Redis, the probes and the load generator all share
  its 4 cores / 8 threads; the Docker VM gets 6 of them. Adding a container adds load to the same CPUs.
- Docker Desktop runs PostgreSQL in a WSL2 VM on a virtual disk, so commit (fsync) latency is not that of a server.
- All traffic is local (loopback and the Docker network). There is no real network latency.
- `demo.work` only sleeps. A real handler would use CPU or wait on I/O, and the numbers would change.
- Only the burst repeats were run three times. Drain, fixed-rate and 5-worker rows are single runs.
- In one run (`repeat-w3-c4-s1-j1000-r2`) the PostgreSQL counters went backwards, so its commits and fsync columns
  are negative and were ignored. Its throughput and latency columns are valid.
- Free memory differed between sets of runs (1.4 GB for the first matrix, 3.1 GB at the start of the last suite),
  which makes comparisons across sets unreliable.
- These are measurements of this setup, not capacity claims.
