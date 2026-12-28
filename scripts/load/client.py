#!/usr/bin/env python3
"""Small HTTP client for the chaos and load scripts. Standard library only.

  seed   submit demo.work jobs (and diamond workflows), retrying through outages
  idem   send the same Idempotency-Key many times at once and check one job comes out
  bench  submit a burst of jobs and report the submit latency percentiles
"""
import argparse
import datetime
import http.client
import json
import os
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

# 127.0.0.1, not "localhost": on Windows "localhost" tries ::1 first, the port is published on IPv4 only, and every
# new connection then waits about 2 s before falling back to IPv4.
HOST = os.environ.get("API_HOST", "127.0.0.1")
PORT = int(os.environ.get("API_PORT", "18080"))
PASSWORD = "Harness-Passw0rd"
local = threading.local()


def request(method, path, body=None, token=None, headers=None, timeout=10):
    """One request on a kept-alive connection per thread. Returns (status, parsed body or None)."""
    head = {"Content-Type": "application/json"}
    if token:
        head["Authorization"] = "Bearer " + token
    head.update(headers or {})
    if getattr(local, "conn", None) is None:
        local.conn = http.client.HTTPConnection(HOST, PORT, timeout=timeout)
    try:
        local.conn.request(method, path, None if body is None else json.dumps(body), head)
        response = local.conn.getresponse()
        data = response.read()
    except (OSError, http.client.HTTPException):
        local.conn.close()
        local.conn = None
        raise
    try:
        return response.status, json.loads(data) if data else None
    except ValueError:
        return response.status, None


def new_user():
    name = "harness-" + uuid.uuid4().hex[:12]
    credentials = {"username": name, "password": PASSWORD}
    status, _ = request("POST", "/api/v1/auth/register", credentials)
    if status != 201:
        sys.exit("register failed with status %s" % status)
    status, body = request("POST", "/api/v1/auth/login", credentials)
    if status != 200:
        sys.exit("login failed with status %s" % status)
    return body["accessToken"]


def submit_until_accepted(token, body, key, deadline):
    """Retries with the same Idempotency-Key, so a lost response cannot create a second job."""
    while True:
        try:
            status, response = request("POST", "/api/v1/jobs", body, token, {"Idempotency-Key": key})
            if status in (200, 201):
                return response["id"]
            if status < 500 and status != 429:
                raise RuntimeError("submit rejected with status %s: %s" % (status, response))
        except (OSError, http.client.HTTPException):
            pass
        if time.monotonic() > deadline:
            raise RuntimeError("submit not accepted before the deadline")
        time.sleep(0.5)


def diamond(duration_ms):
    jobs = [{"key": k, "type": "demo.work", "payload": {"durationMs": duration_ms}, "maxAttempts": 5}
            for k in "abcd"]
    edges = [("a", "b"), ("a", "c"), ("b", "d"), ("c", "d")]
    return {"name": "harness-diamond", "jobs": jobs,
            "dependencies": [{"from": f, "to": t} for f, t in edges]}


def seed(args):
    token = new_user()
    for _ in range(args.workflows):
        status, response = request("POST", "/api/v1/workflows", diamond(args.duration_ms), token)
        if status != 201:
            sys.exit("workflow submit failed with status %s: %s" % (status, response))

    body = {"type": "demo.work", "payload": {"durationMs": args.duration_ms}, "maxAttempts": 5}
    if args.delay_seconds:
        body["delaySeconds"] = args.delay_seconds
    deadline = time.monotonic() + args.deadline_seconds

    def one(_):
        job_id = submit_until_accepted(token, body, uuid.uuid4().hex, deadline)
        if args.pace_ms:
            time.sleep(args.pace_ms / 1000)
        return job_id

    with ThreadPoolExecutor(max_workers=8) as pool:
        ids = list(pool.map(one, range(args.jobs)))
    with open(args.out, "a", encoding="ascii", newline="\n") as out:
        out.writelines(job_id + "\n" for job_id in ids)
    print("accepted %d jobs and %d workflows" % (len(ids), args.workflows))


def idem(args):
    token = new_user()
    key = uuid.uuid4().hex
    body = {"type": "demo.work", "payload": {"durationMs": 50}}
    start = threading.Barrier(args.requests)

    def one(_):
        start.wait()
        status, response = request("POST", "/api/v1/jobs", body, token, {"Idempotency-Key": key}, timeout=60)
        return status, (response or {}).get("id")

    with ThreadPoolExecutor(max_workers=args.requests) as pool:
        results = list(pool.map(one, range(args.requests)))
    statuses = sorted(status for status, _ in results)
    ids = {job_id for _, job_id in results}
    print("statuses: 201 x %d, 200 x %d, other %d; distinct ids: %d"
          % (statuses.count(201), statuses.count(200),
             len([s for s in statuses if s not in (200, 201)]), len(ids)))
    if statuses.count(201) != 1 or statuses.count(200) != args.requests - 1 or len(ids) != 1 or None in ids:
        sys.exit(1)
    with open(args.out, "a", encoding="ascii", newline="\n") as out:
        out.write(ids.pop() + "\n")


def percentile(sorted_values, fraction):
    """Nearest-rank percentile."""
    rank = max(1, int(fraction * len(sorted_values) + 0.999999))
    return sorted_values[rank - 1]


def bench(args):
    """Without --rate: as fast as the client threads allow (a burst). With --rate: one submit every 1/rate s."""
    tokens = [new_user() for _ in range(args.users)]
    body = {"type": "demo.work", "payload": {"durationMs": args.duration_ms}}
    if args.delay_seconds:
        # One shared due time, so all jobs wait in jobs:scheduled until the submits are done.
        due = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=args.delay_seconds)
        body["runAt"] = due.strftime("%Y-%m-%dT%H:%M:%SZ")
    started = time.perf_counter()

    def one(index):
        if args.rate:
            delay = started + index / args.rate - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
        # The server closes a kept-alive connection after 100 requests (Tomcat default), so some
        # submits open a new connection. They are counted so their cost can be seen.
        conn = getattr(local, "conn", None)
        new_connection = conn is None or conn.sock is None
        sent = time.perf_counter()
        status, _ = request("POST", "/api/v1/jobs", body, tokens[index % len(tokens)], timeout=60)
        if status != 201:
            raise RuntimeError("submit failed with status %s" % status)
        return (time.perf_counter() - sent) * 1000, new_connection

    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        results = list(pool.map(one, range(args.jobs)))
    elapsed = time.perf_counter() - started
    if args.latency_file:
        with open(args.latency_file, "w", encoding="ascii", newline="\n") as out:
            out.write("index,ms,new_connection\n")
            out.writelines("%d,%.1f,%d\n" % (i, ms, new) for i, (ms, new) in enumerate(results))
    latencies = sorted(ms for ms, _ in results)
    reused = sorted(ms for ms, new in results if not new)
    print(json.dumps({"p50": round(percentile(latencies, 0.50), 1),
                      "p95": round(percentile(latencies, 0.95), 1),
                      "p99": round(percentile(latencies, 0.99), 1),
                      "rate": round(args.jobs / elapsed, 1),
                      "slow": len([ms for ms in latencies if ms > 1000]),
                      "new_connections": len([1 for _, new in results if new]),
                      "p99_reused": round(percentile(reused, 0.99), 1) if reused else None}))


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)

    p = commands.add_parser("seed")
    p.add_argument("--jobs", type=int, required=True)
    p.add_argument("--duration-ms", type=int, default=500)
    p.add_argument("--delay-seconds", type=int, default=0)
    p.add_argument("--workflows", type=int, default=0)
    p.add_argument("--pace-ms", type=int, default=0, help="pause per submit thread, to spread the load")
    p.add_argument("--deadline-seconds", type=int, default=240)
    p.add_argument("--out", required=True)
    p.set_defaults(run=seed)

    p = commands.add_parser("idem")
    p.add_argument("--requests", type=int, default=50)
    p.add_argument("--out", required=True)
    p.set_defaults(run=idem)

    p = commands.add_parser("bench")
    p.add_argument("--jobs", type=int, required=True)
    p.add_argument("--duration-ms", type=int, default=50)
    p.add_argument("--users", type=int, default=10)
    p.add_argument("--concurrency", type=int, default=16)
    p.add_argument("--rate", type=float, default=0, help="submits per second; 0 = as fast as possible")
    p.add_argument("--latency-file", help="write one line per submit: index, milliseconds, new connection")
    p.add_argument("--delay-seconds", type=int, default=0,
                   help="every job becomes due this many seconds after the bench starts (drain test)")
    p.set_defaults(run=bench)

    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
