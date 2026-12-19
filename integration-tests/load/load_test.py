#!/usr/bin/env python3
"""Load and soak test for an OpenCanard server (#33).

Creates N users through the REST API, gives each one a table in its own database, then runs a mix of small and large
queries from many concurrent ADBC Flight SQL connections (and, with --raw-flight, OpenCanard's own Flight protocol)
for a fixed time. While it runs it samples the server process (resident memory, open file descriptors, threads) from
/proc, and the server's /metrics when --metrics-token or the admin can read them, so leaks over time show up as a
trend in the CSV it writes.

    pip install adbc-driver-flightsql adbc-driver-manager pyarrow
    python3 integration-tests/load/load_test.py --admin admin:change-me --users 20 --clients-per-user 2 \\
        --duration 600 --server-pid "$(pgrep -f io.opencanard.server.OpenCanardServer)"

A soak test is the same run for hours: --duration 14400. With --parquet-dir (a directory the server may read:
sandbox.allowed.directories), the large queries read a Parquet file written there instead of a table.

Exit status: 0 when the error rate stays under --max-error-rate and no sample shows a growth larger than
--max-fd-growth file descriptors; 1 otherwise. Users created by the run are deleted at the end (--keep-users keeps
them).
"""
import argparse
import base64
import csv
import json
import os
import random
import statistics
import sys
import threading
import time
import urllib.error
import urllib.request

import adbc_driver_flightsql.dbapi as flight_sql
import pyarrow.flight as flight


def rest(args, method, path, body=None, auth=None):
    request = urllib.request.Request(args.rest + path, method=method,
                                     data=json.dumps(body).encode() if body is not None else None)
    request.add_header("Content-Type", "application/json")
    if auth:
        request.add_header("Authorization", "Basic " + base64.b64encode(auth.encode()).decode())
    with urllib.request.urlopen(request, timeout=60) as response:
        text = response.read()
        return json.loads(text) if text else None


class Stats:
    def __init__(self):
        self.lock = threading.Lock()
        self.latencies = {"small": [], "large": [], "raw": []}
        self.errors = {}
        self.ok = 0

    def record(self, kind, seconds):
        with self.lock:
            self.ok += 1
            self.latencies[kind].append(seconds)

    def error(self, kind, e):
        key = f"{kind}: {type(e).__name__}: {str(e).splitlines()[0][:120]}"
        with self.lock:
            self.errors[key] = self.errors.get(key, 0) + 1

    def total_errors(self):
        with self.lock:
            return sum(self.errors.values())


def setup_user(args, name, password):
    try:
        rest(args, "POST", "/management/users", {"username": name, "password": password}, auth=args.admin)
    except urllib.error.HTTPError as e:
        if e.code != 409:  # already there from an earlier run
            raise
    with connect(args, name, password) as conn, conn.cursor() as cur:
        cur.execute("CREATE OR REPLACE TABLE load_small AS SELECT range AS id, 'row ' || range AS txt FROM range(1000)")
        cur.execute(f"CREATE OR REPLACE TABLE load_large AS SELECT range AS id, random() AS v, "
                    f"md5(range::VARCHAR) AS h FROM range({args.large_rows})")


def connect(args, user, password):
    return flight_sql.connect(args.flight, db_kwargs={"username": user, "password": password}, autocommit=True)


def large_query(args):
    if args.parquet_dir:
        return f"SELECT count(*), avg(v), max(h) FROM read_parquet('{args.parquet_dir}/load.parquet')"
    if random.random() < 0.5:
        return "SELECT * FROM load_large"  # streams every row
    return "SELECT h, count(*), avg(v) FROM load_large GROUP BY h ORDER BY 2 DESC LIMIT 100"


def client(args, stats, user, password, stop):
    """One client: an ADBC connection, reopened every --reconnect-every queries (connection churn)."""
    queries = 0
    conn = None
    while not stop.is_set():
        try:
            if conn is None:
                conn = connect(args, user, password)
            kind = "large" if random.random() < args.large_ratio else "small"
            sql = large_query(args) if kind == "large" else \
                f"SELECT * FROM load_small WHERE id BETWEEN {random.randint(0, 900)} AND {random.randint(900, 999)}"
            started = time.perf_counter()
            with conn.cursor() as cur:
                cur.execute(sql)
                cur.fetch_arrow_table()
            stats.record(kind, time.perf_counter() - started)
            queries += 1
            if args.reconnect_every and queries % args.reconnect_every == 0:
                conn.close()
                conn = None
        except Exception as e:  # noqa: BLE001 - every failure is counted
            stats.error("adbc", e)
            if conn is not None:
                try:
                    conn.close()
                except Exception:  # noqa: BLE001
                    pass
                conn = None
            time.sleep(0.5)
    if conn is not None:
        conn.close()


def raw_client(args, stats, user, password, stop):
    """OpenCanard's own protocol: SQL in the descriptor, Basic credentials on every call."""
    token = base64.b64encode(f"{user}:{password}".encode()).decode()
    options = flight.FlightCallOptions(headers=[(b"authorization", f"Basic {token}".encode())])
    client_ = flight.FlightClient(args.flight)
    while not stop.is_set():
        try:
            started = time.perf_counter()
            info = client_.get_flight_info(flight.FlightDescriptor.for_command(b"SELECT * FROM load_small"), options)
            client_.do_get(info.endpoints[0].ticket, options).read_all()
            stats.record("raw", time.perf_counter() - started)
        except Exception as e:  # noqa: BLE001
            stats.error("raw", e)
            time.sleep(0.5)
    client_.close()


def proc_sample(pid):
    if not pid:
        return {}
    out = {}
    try:
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    out["rss_mb"] = int(line.split()[1]) // 1024
                elif line.startswith("Threads:"):
                    out["threads"] = int(line.split()[1])
        out["fds"] = len(os.listdir(f"/proc/{pid}/fd"))
    except OSError:
        pass
    return out


def metrics_sample(args):
    """A few gauges from GET /metrics (#29), when the server has it."""
    request = urllib.request.Request(args.rest + "/metrics")
    if args.metrics_token:
        request.add_header("Authorization", "Bearer " + args.metrics_token)
    else:
        request.add_header("Authorization", "Basic " + base64.b64encode(args.admin.encode()).decode())
    wanted = {"opencanard_arrow_allocated_bytes": "arrow_mb", "opencanard_running_queries": "running",
              'jvm_memory_used_bytes{area="heap"}': "heap_mb",
              'jvm_buffer_pool_used_bytes{pool="direct"}': "direct_mb"}
    out = {}
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            for line in response.read().decode().splitlines():
                name, _, value = line.rpartition(" ")
                if name in wanted:
                    v = float(value)
                    out[wanted[name]] = round(v / 1048576, 1) if wanted[name].endswith("_mb") else int(v)
    except (urllib.error.URLError, ValueError):
        pass
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--flight", default="grpc://localhost:8815")
    p.add_argument("--rest", default="http://localhost:8084")
    p.add_argument("--admin", required=True, help="user:password of an admin, to create the test users")
    p.add_argument("--users", type=int, default=10)
    p.add_argument("--clients-per-user", type=int, default=2)
    p.add_argument("--raw-flight", action="store_true", help="one extra client per user on the own Flight protocol")
    p.add_argument("--duration", type=int, default=300, help="seconds")
    p.add_argument("--large-ratio", type=float, default=0.2, help="share of large queries")
    p.add_argument("--large-rows", type=int, default=2_000_000)
    p.add_argument("--reconnect-every", type=int, default=50, help="queries per connection; 0 keeps it open")
    p.add_argument("--parquet-dir", help="a directory in sandbox.allowed.directories, shared with the server")
    p.add_argument("--server-pid", type=int, help="sample /proc/<pid> (same host)")
    p.add_argument("--metrics-token", help="bearer token of GET /metrics (metrics.token)")
    p.add_argument("--sample-every", type=int, default=10, help="seconds")
    p.add_argument("--out", default="load-samples.csv")
    p.add_argument("--max-error-rate", type=float, default=0.01)
    p.add_argument("--max-fd-growth", type=int, default=200)
    p.add_argument("--keep-users", action="store_true")
    args = p.parse_args()

    if args.parquet_dir:
        import pyarrow as pa
        import pyarrow.parquet as pq
        n = args.large_rows
        pq.write_table(pa.table({"id": pa.array(range(n)), "v": pa.array([random.random() for _ in range(n)]),
                                 "h": pa.array([f"{i:08x}" for i in range(n)])}),
                       os.path.join(args.parquet_dir, "load.parquet"))

    users = [(f"load{i:03d}", f"load{i:03d}-password") for i in range(args.users)]
    print(f"setting up {len(users)} users ...", flush=True)
    for name, password in users:
        setup_user(args, name, password)

    stats = Stats()
    stop = threading.Event()
    threads = []
    for name, password in users:
        for _ in range(args.clients_per_user):
            threads.append(threading.Thread(target=client, args=(args, stats, name, password, stop), daemon=True))
        if args.raw_flight:
            threads.append(threading.Thread(target=raw_client, args=(args, stats, name, password, stop), daemon=True))
    print(f"{len(threads)} concurrent clients for {args.duration} s", flush=True)
    for t in threads:
        t.start()

    samples = []
    started = time.time()
    with open(args.out, "w", newline="") as f:
        fields = ["t", "ok", "errors", "rss_mb", "fds", "threads", "heap_mb", "direct_mb", "arrow_mb", "running"]
        writer = csv.DictWriter(f, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        while time.time() - started < args.duration:
            time.sleep(args.sample_every)
            row = {"t": int(time.time() - started), "ok": stats.ok, "errors": stats.total_errors()}
            row.update(proc_sample(args.server_pid))
            row.update(metrics_sample(args))
            samples.append(row)
            writer.writerow(row)
            f.flush()
            print(" ".join(f"{k}={v}" for k, v in row.items()), flush=True)
    stop.set()
    for t in threads:
        t.join(timeout=120)

    total = stats.ok + stats.total_errors()
    error_rate = stats.total_errors() / total if total else 1.0
    print(f"\n{stats.ok} queries ok, {stats.total_errors()} errors ({error_rate:.2%}) in {args.duration} s, "
          f"{stats.ok / args.duration:.1f} queries/s")
    for kind, values in stats.latencies.items():
        if values:
            values.sort()
            p95 = values[int(len(values) * 0.95) - 1] if len(values) > 1 else values[0]
            print(f"  {kind:5}: {len(values)} queries, median {statistics.median(values) * 1000:.0f} ms, "
                  f"p95 {p95 * 1000:.0f} ms, max {values[-1] * 1000:.0f} ms")
    for message, count in sorted(stats.errors.items(), key=lambda x: -x[1])[:10]:
        print(f"  {count} x {message}")

    failed = error_rate > args.max_error_rate
    fds = [s["fds"] for s in samples if "fds" in s]
    if len(fds) >= 2:
        # compare the first and last quarter, not single samples: churn makes the count move
        q = max(1, len(fds) // 4)
        growth = statistics.mean(fds[-q:]) - statistics.mean(fds[:q])
        print(f"open file descriptors: {fds[0]} -> {fds[-1]} (growth between first and last quarter {growth:.0f})")
        failed |= growth > args.max_fd_growth
    rss = [s["rss_mb"] for s in samples if "rss_mb" in s]
    if rss:
        print(f"resident memory: {rss[0]} MB -> {rss[-1]} MB (max {max(rss)} MB)")
    print(f"samples written to {args.out}")

    if not args.keep_users:
        for name, _ in users:
            try:
                rest(args, "DELETE", "/management/users/" + name, auth=args.admin)
            except urllib.error.HTTPError as e:
                print(f"could not delete {name}: {e}", file=sys.stderr)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
