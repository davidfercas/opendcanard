# Monitoring and audit

OpenCanard exposes three operational endpoints on the REST port and writes an audit log (#29).

| Endpoint | Auth | Answer |
| --- | --- | --- |
| `GET /health` | none | Liveness: `200 {"status": "UP"}` while the process answers HTTP. |
| `GET /ready` | none | Readiness: `200 {"status": "READY"}` once the Arrow Flight server has started and the metadata database answers; `503 {"status": "NOT_READY", "reason"}` otherwise. Point a load balancer or a Kubernetes `readinessProbe` here. |
| `GET /metrics` | admin, or `Bearer <metrics.token>` | Metrics in the Prometheus text format. |

## Metrics

`/metrics` is on the REST port, so it is protected: an admin's Basic credentials or JWT, or the token set in
`metrics.token` (`Authorization: Bearer <token>`), which is what Prometheus should use. Without either it answers
`401`; a signed-in user without the `admin` role gets `403`. `metrics.enabled=false` turns it off (`404`).

```yaml
# prometheus.yml
scrape_configs:
  - job_name: opencanard
    scheme: https            # http when TLS is off
    metrics_path: /metrics
    authorization:
      credentials_file: /etc/prometheus/opencanard.token   # the value of metrics.token
    static_configs:
      - targets: ['opencanard.example.com:8084']
```

| Metric | Type | Labels | Meaning |
| --- | --- | --- | --- |
| `opencanard_queries_total` | counter | `protocol` (`console`, `flight`, `flight_sql`), `status` (`ok`, `error`, `cancelled`, `timeout`, `refused`) | Queries that ended. `refused`: stopped before they started by a concurrency limit. |
| `opencanard_query_duration_seconds` | histogram | `protocol` | Duration of the queries that ended (buckets from 5 ms to 1 h). |
| `opencanard_running_queries` | gauge | | Queries running now. |
| `opencanard_logins_total` | counter | `channel` (`rest`, `flight`), `result` (`success`, `failure`) | Sign-ins with a password. A rising `failure` rate is a password-guessing attack. |
| `opencanard_arrow_allocated_bytes` | gauge | | Memory held by the Arrow allocator now. |
| `opencanard_arrow_peak_bytes` | gauge | | Most memory the Arrow allocator has held since the start. |
| `opencanard_arrow_limit_bytes` | gauge | | Its limit (`arrow.memory.mb`). |
| `jvm_memory_used_bytes`, `jvm_memory_max_bytes` | gauge | `area` (`heap`, `nonheap`) | JVM memory. |
| `jvm_buffer_pool_used_bytes` | gauge | `pool` (`direct`, `mapped`, ...) | NIO buffers, outside the heap. |
| `jvm_threads_live` | gauge | | Live JVM threads. |
| `jvm_gc_collection_seconds_total` | counter | `gc` | Time spent in garbage collection. |
| `process_open_fds`, `process_max_fds` | gauge | | Open file descriptors (Linux, macOS). Each open user database holds some. |
| `process_cpu_seconds_total` | counter | | CPU time of the server process. |
| `process_uptime_seconds` | gauge | | Seconds since the start. |

Useful alerts and panels:

- error rate: `sum(rate(opencanard_queries_total{status="error"}[5m])) / sum(rate(opencanard_queries_total[5m]))`;
- p95 latency per protocol: `histogram_quantile(0.95, sum by (le, protocol) (rate(opencanard_query_duration_seconds_bucket[5m])))`;
- failed sign-ins: `sum(rate(opencanard_logins_total{result="failure"}[5m])) > 1`;
- Arrow memory close to its limit: `opencanard_arrow_allocated_bytes / opencanard_arrow_limit_bytes > 0.8`;
- file descriptors: `process_open_fds / process_max_fds > 0.8`.

DuckDB's own memory (`memory_limit`, per database) is native memory: it shows in the process's resident memory, not in
the JVM metrics. Watch the host or container memory for it.

## Audit log

`logs/audit.log` holds one JSON object per line, apart from the server log. It is defined in `conf/log4j2.xml`
(logger `opencanard.audit`, rolled daily and at 100 MB, 30 files kept); set its level to `off` there to turn it off,
or send it to syslog or another appender.

| `event` | Fields | When |
| --- | --- | --- |
| `login` | `channel` (`rest`, `flight`), `user`, `address`, `result` | Every sign-in with a password (`POST /api/login`, Basic on the REST API and on the Flight port). `address` is `null` on the Flight port. |
| `admin` | `user`, `address`, `method`, `path`, `status` | Every change through the REST API (`POST`, `PUT`, `DELETE`): users, roles, privileges, passwords, settings, extensions, storages, sources. Request bodies, and so passwords and secrets, are never written. |
| `shutdown` | `user`, `address` | `POST /management/shutdown`. |
| `query` | `user`, `protocol`, `status`, `durationMs`, `sql` | Every query from the console, Arrow Flight and Flight SQL. |

```json
{"time":"2026-12-19T10:02:11.481Z","event":"login","channel":"rest","user":"alice","address":"10.0.0.7","result":"failure"}
{"time":"2026-12-19T10:02:15.002Z","event":"admin","user":"admin","address":"10.0.0.2","method":"PUT","path":"/management/users/alice/privileges/READ_ONLY","status":200}
{"time":"2026-12-19T10:03:40.930Z","event":"query","user":"alice","protocol":"flight_sql","status":"ok","durationMs":812,"sql":"SELECT region, sum(amount) FROM sales GROUP BY 1"}
```

- `audit.query.text` (`opencanard.properties`): `truncated` (default) keeps the first 200 characters of the SQL,
  `full` all of it (up to 4000 characters), `off` none. Literals in SQL can hold personal data: choose accordingly.
- `audit.queries=false` leaves queries out and keeps the other events.
