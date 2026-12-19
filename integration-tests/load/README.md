# Load and soak tests (#33)

`load_test.py` drives a running server with many concurrent clients and watches it for leaks.

- It creates `--users` users through the REST API (`load000`, `load001`, ...) and gives each one a small table and a
  large one (`--large-rows`, 2 million by default) in its own database.
- `--clients-per-user` ADBC Flight SQL connections per user run a mix of small queries and large ones
  (`--large-ratio`, 20 %): full scans that stream every row, and aggregations. Connections are closed and opened
  again every `--reconnect-every` queries, which exercises the per-user database open/close and the `UserDatabases`
  locking. `--raw-flight` adds a client per user on OpenCanard's own Flight protocol.
- Every `--sample-every` seconds it records the server's resident memory, open file descriptors and threads (from
  `/proc/<--server-pid>`, same host only) and, when the server has `GET /metrics` (#29), heap, direct buffers,
  Arrow allocator memory and running queries. The samples go to `--out` (CSV) and to the console.
- At the end it prints throughput, median / p95 / max latency per kind of query and the most frequent errors, deletes
  its users (`--keep-users` keeps them), and exits with 1 when the error rate is above `--max-error-rate` (1 %) or the
  open file descriptors grew by more than `--max-fd-growth` between the first and the last quarter of the run.

```bash
pip install adbc-driver-flightsql adbc-driver-manager pyarrow
PID="$(pgrep -f io.opencanard.server.OpenCanardServer)"

# load: 20 users x 2 connections for 10 minutes
python3 integration-tests/load/load_test.py --admin admin:change-me --users 20 --clients-per-user 2 \
    --duration 600 --server-pid "$PID"

# soak: 4 hours, plot load-samples.csv (rss_mb, fds, heap_mb, direct_mb, arrow_mb over t)
python3 integration-tests/load/load_test.py --admin admin:change-me --users 10 --duration 14400 \
    --sample-every 60 --server-pid "$PID" --metrics-token "$OPENCANARD_METRICS_TOKEN"

# Parquet: the directory must be in sandbox.allowed.directories and readable by the server
python3 integration-tests/load/load_test.py --admin admin:change-me --parquet-dir /data/shared --server-pid "$PID"
```

Raise the server's limits for a load test, or it measures them instead of the server: `query.max.per.user`,
`query.max.total`, `arrow.memory.mb`, and the brute-force limits if you change the script to use wrong passwords.

`integration-tests/flight-sql/run.sh` runs a 30-second smoke version of it in CI.

What to look for in the samples is in [docs/deployment.md](../../docs/deployment.md#sizing-and-load).
