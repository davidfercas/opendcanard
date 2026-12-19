# Configuration

OpenCanard is configured through a properties file plus a few JVM system properties that the start
scripts set for you.

> This page describes what the current source code does. Properties that exist in the sample file
> but are not read by the server yet are marked as such.

## Distribution layout

`mvn package` builds `opencanard-server/target/opencanard.zip`, which unpacks to:

```
opencanard/
├── bin/        start.sh, start.bat
├── conf/       opencanard.properties, log4j2.xml
├── lib/        opencanard-server-0.1.0.jar and external/ (dependencies)
├── data/       the analytics DuckDB database, and users/ with one DuckDB file per user (created at runtime)
├── metadata/   the metadata DuckDB database with users (created at runtime)
└── logs/       log output (created at runtime)
```

Run `bin/start.sh` (or `bin\start.bat` on Windows) from any directory; the scripts resolve the
installation directory themselves.

## `conf/opencanard.properties`

| Property | Default | Effect |
| --- | --- | --- |
| `opencanard.host` | `0.0.0.0` | Interface the Arrow Flight server and the REST API bind to. `127.0.0.1` behind a reverse proxy on the same host. |
| `opencanard.port` | `8815` | Arrow Flight (gRPC) port. |
| `opencanard.rest.port` | `8084` | REST API port. |
| `opencanard.rest.host` | *(`opencanard.host`)* | Interface of the REST API, when it must differ from the Flight one. |
| `tls.enabled` | `false` | `true` turns on TLS on the Flight port (`grpc+tls://`) and HTTPS on the REST port. See [TLS](authentication.md#tls). |
| `tls.certFile` | *(not set)* | With `tls.enabled=true`: PEM file with the server certificate, then the intermediate certificates (for example Let's Encrypt's `fullchain.pem`). A relative path is inside `conf/`. |
| `tls.keyFile` | *(not set)* | With `tls.enabled=true`: PEM file with the unencrypted private key in PKCS#8 (`BEGIN PRIVATE KEY`). RSA, EC and Ed25519 keys work. |
| `tls.rest.enabled` | `true` | `false` keeps plain HTTP on the REST port while the Flight port uses TLS. |
| `tls.clientCaFile` | *(not set)* | PEM file with one or more CA certificates. When set, the Flight port requires a client certificate signed by one of them (mutual TLS); the REST port does not. |
| `opencanard.db` | `opencanard.duckdb` | File name of the analytics database, inside `data/`. |
| `metadatadb.db` | `metadata.duckdb` | File name of the metadata database, inside `metadata/`. |
| `arrow.memory.mb` | `512` | Upper limit, in MB, of the Arrow memory allocator. |
| `opencanard.storage.key` | *(not set)* | Passphrase that encrypts the S3 secret keys kept in the metadata database. When not set, a random key is created in `conf/storage.key` on the first start. |
| `jwt.secret` | *(not set)* | Key that signs the JWTs of the REST login, at least 32 bytes. When not set (and `OPENCANARD_JWT_SECRET` is not set either), a random key is created in `metadata/jwt.key` on the first start. See [JWT signing key](authentication.md#jwt-signing-key). |
| `jwt.expiry.minutes` | `60` | Lifetime of a JWT, in minutes. |
| `console.history.size` | `10` | Past queries kept per user in the web console's **History** (0 turns it off, at most 100). |
| `sandbox.allowed.directories` | *(not set)* | Comma-separated directories (absolute paths) or URL prefixes that the queries of every non-admin user may read and write, besides its own database and S3 storages, for example `/data/events/`. Everything else is refused, see [DuckDB sandbox](authentication.md#duckdb-sandbox). SQLite [sources](web-console.md#database-sources) must be inside one of these directories. |
| `duckdb.memory_limit` | *(not set: 80% of the RAM)* | Most memory each database may use, such as `4GB` or `50%`. See [Resource limits](#resource-limits). |
| `duckdb.threads` | *(not set: all cores)* | Most CPU threads each database may use. |
| `duckdb.temp_directory` | *(not set: `<file>.tmp` next to each database)* | Where queries spill data that does not fit in memory; each database gets its own subfolder. A relative path is inside `data/`. |
| `duckdb.max_temp_directory_size` | *(not set: 90% of the free disk)* | Most disk each database may use for spilled data, such as `20GB`. |
| `query.timeout.seconds` | `0` (no limit) | Queries that run longer are cancelled. |
| `query.max.per.user` | `0` (no limit) | Most queries one user may run at the same time. |
| `query.max.total` | `0` (no limit) | Most queries all users together may run at the same time. |
| `query.max.result.rows` | `0` (no limit) | Most rows one Arrow Flight or Flight SQL result may send. |
| `query.max.result.mb` | `0` (no limit) | Most megabytes of Arrow data one Arrow Flight or Flight SQL result may send. |
| `metrics.enabled` | `true` | `false` turns `GET /metrics` off. See [Monitoring](monitoring.md). |
| `metrics.token` | *(not set)* | A bearer token that reads `GET /metrics` without an admin login, for Prometheus. |
| `audit.query.text` | `truncated` | How much SQL the audit log keeps: `off`, `truncated` (200 characters) or `full`. |
| `audit.queries` | `true` | `false` leaves queries out of the audit log. |
| `tpch.max.scale.factor` | `10` | Largest scale factor users may pick in **Options › TPCH Generator** (scale factor 1 is about 250 MB). `0` turns the generator off. |

Logging is configured in `conf/log4j2.xml`. Configuration files of earlier versions may still contain `log.level`
and `log.file`; the server never read them, and they can be deleted. The `tls.*` properties, ignored before #10,
are read now: check that an old file does not contain `tls.enabled=true` with paths that do not exist, or the
server will not start.

## System properties

The start scripts pass these to the JVM. All six are required; the server exits with
`Missing system property` if one is absent.

| Property | Set by the scripts to | Purpose |
| --- | --- | --- |
| `conf.dir` | `<install>/conf` | Directory containing `opencanard.properties`. |
| `data.dir` | `<install>/data` | Location of the analytics database. |
| `metadata.dir` | `<install>/metadata` | Location of the metadata database. |
| `log.dir` | `<install>/logs` | Log directory passed to the application. |
| `admin.user` | `$OPENCANARD_ADMIN_USER` | Username of the admin created when the metadata database is created. |
| `admin.password` | `$OPENCANARD_ADMIN_PASSWORD` | Password of that admin (stored as a bcrypt hash). |

`admin.user` and `admin.password` are only *used* when `metadata/metadata.duckdb` does not exist yet;
afterwards they are still required but have no effect, and changing them does not change the stored user.

The scripts also set `--add-opens=java.base/java.nio=ALL-UNNAMED` (required by Apache Arrow on
Java 17), `-Xms512m`, `-Xmx2g` and `-Dfile.encoding=UTF-8`. The heap can be changed without editing the script through the `OPENCANARD_XMS` and `OPENCANARD_XMX`
environment variables; `OPENCANARD_JAVA_OPTS` appends extra JVM options and `JAVA_HOME` selects the JDK.
See [Deployment](deployment.md) for the systemd service and Docker image.

## Logging

Logging is defined in `conf/log4j2.xml`: INFO level to the console and to `logs/opencanard.log`, and the
[audit log](monitoring.md#audit-log) to `logs/audit.log`.
The start scripts load it with `-Dlog4j.configurationFile=<install>/conf/log4j2.xml`, because `conf/` is not
on the classpath. If you start the JVM by other means, pass that property yourself; without it log4j uses
its built-in default and only prints ERROR messages to the console. Add `-Dlog4j2.debug=true` to see which
configuration file log4j loaded.
The log file path in that file is relative to the **working directory** the server is started from,
not to `log.dir`. `bin/start.sh` changes into the installation directory before starting the server, so
the log ends up in `logs/`; if you start the JVM by other means, do it from the installation directory.

## Databases and startup behavior

- The analytics database (`data/opencanard.duckdb`) and the metadata database
  (`metadata/metadata.duckdb`) are opened in read-write mode and are created if they do not exist.
  When the metadata database is created, the server also creates the `opencanard_users`, `opencanard_roles` and
  `opencanard_user_roles` tables and inserts the admin user (with the role `admin`) from `admin.user` / `admin.password`.
- On startup the server runs `INSTALL arrow;` and `LOAD arrow;` in DuckDB. DuckDB downloads
  extensions on first use, so the first start may need Internet access.
- To query Parquet files or S3 data, use DuckDB's own functions from your SQL
  (for example `SELECT * FROM read_parquet('...')`). Configuring S3 credentials is not exposed
  through OpenCanard's properties.

## Resource limits

By default every query runs with DuckDB's defaults: it can use most of the host's memory and every core, and it
runs until it finishes, so one user can slow down or stop the server for everyone. An admin sets limits for all
users in the web console (**Administration › DuckDB settings**) or with
[`PUT /management/settings`](rest-api.md#server-settings).

| Setting | Applies to | Default |
| --- | --- | --- |
| `memory_limit` | each database | 80% of the RAM |
| `threads` | each database | all cores |
| `temp_directory` | each database, in its own subfolder | `<file>.tmp` next to the database |
| `max_temp_directory_size` | each database | 90% of the free disk space |
| `query_timeout_seconds` | each query (console, Arrow Flight, Flight SQL) | no limit |
| `max_queries_per_user` | each user | no limit |
| `max_queries_total` | the whole server | no limit |
| `max_result_rows` | each Arrow Flight / Flight SQL result | no limit |
| `max_result_mb` | each Arrow Flight / Flight SQL result | no limit |
| `tpch_max_scale_factor` | each generation of Options › TPCH Generator | 10 |

- **Where a value comes from**: the value set from the console (stored in the table `opencanard_settings` of the
  metadata database) wins; when there is none, the property of the same setting in `opencanard.properties` (table
  above); otherwise the default. Clearing a field in the console goes back to the property or the default.
- **Per database**: every user has their own DuckDB database, opened as its own DuckDB instance, so a memory limit of
  `4GB` lets each user's queries use up to 4 GB. Admins share the metadata database, which gets the same limits. To cap
  the server's total memory, pick a value that, multiplied by the number of users who query at the same time, fits
  the host. Arrow buffers are limited separately by `arrow.memory.mb`.
- **When they apply**: DuckDB settings are applied to a user's database when it is opened, before the sandbox locks
  its configuration ([#24](authentication.md#duckdb-sandbox)); a locked database cannot take new values, so after a change
  every open user database is opened again on its user's next connection, once the queries it is running finish.
  The metadata database (admins) takes them right away. Query limits apply to the next query; a new timeout also
  applies to the queries running now.
- **What the client sees**: a query that runs over the timeout is cancelled with *"The query was cancelled: it ran
  longer than the time limit of N seconds set by an administrator."* (SQLSTATE `57014`; Flight status `CANCELLED`).
  A query over the concurrency limits is refused before it starts: HTTP `429` in the console API,
  `RESOURCE_EXHAUSTED` over Arrow Flight and Flight SQL.
- **Result size** (#27): an Arrow Flight or Flight SQL result is counted batch by batch as it is sent. The batch that
  would take it over `max_result_rows` or `max_result_mb` is not sent; the client gets `RESOURCE_EXHAUSTED` with
  *"The result has more than N rows, the most an administrator allows per result. Add a LIMIT or a filter to the
  query."* (or the size equivalent), after the rows already received. The web console keeps its own row limit.
  Statements that change data (`INSERT`, `COPY ... TO`, ...) are not affected. Arrow buffers of Arrow Flight results
  come from the server's allocator, so they also count against `arrow.memory.mb`.
- Users cannot change these settings with `SET`: the sandbox locks the configuration of their database. Admins, on
  the metadata database, can.

## Storage encryption key

The secret access keys of the S3 storages are encrypted (AES-256-GCM) before they are written to
`opencanard_storages`, so a copy of `metadata.duckdb` alone does not reveal them. The key is the first of these
that exists:

1. the environment variable `OPENCANARD_STORAGE_KEY`;
2. the property `opencanard.storage.key` in `opencanard.properties`;
3. the file `metadata/storage.key`, created with random content and owner-only permissions on the first start;
4. the file `conf/storage.key` written by an earlier version, if `metadata/storage.key` does not exist.

The key must survive restarts. Keeping it in `metadata/` does that, because that directory already holds the
database (in Docker it is a volume). For a stronger separation, set the environment variable or the property and
keep the value outside the data volume, for example in a secret manager.

If the key is lost or changed, the saved secrets cannot be decrypted. The storage list then shows "Secret must
be entered again" for each of them, queries fall back to AWS for those paths, and each storage has to be edited to
type its secret again. Anyone who can read both the key and the database can read the secrets.
