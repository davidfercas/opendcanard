# Changelog

All notable changes to OpenCanard are listed here. Versions follow [Semantic Versioning](https://semver.org);
before 1.0.0, a minor version may break compatibility.

## [Unreleased]

### Users and security
- Native TLS (#10): with `tls.enabled=true`, `tls.certFile` and `tls.keyFile` (PEM, PKCS#8 key) the Flight port
  speaks `grpc+tls://` and the REST port and web console `https://`, with the same certificate. `tls.rest.enabled=false`
  keeps plain HTTP on the REST port. `tls.clientCaFile` turns on mutual TLS on the Flight port. A missing, unreadable
  or mismatched certificate or key stops the server at startup. TLS stays off by default; a reverse proxy still works.
  **Upgrade note:** these properties were ignored before; a configuration file with `tls.enabled=true` and paths
  that do not exist now stops the server.
- OpenCanard JDBC driver: `clientCertificate` and `clientKey` options for mutual TLS. The `OpenCanardClient` test
  client gets `--tls`, `--tls-root-certs`, `--client-cert` and `--client-key`.
- Docker image: `curl` is installed, and the `HEALTHCHECK` uses HTTPS when TLS is on.
- Password change (#45): every user changes their own password with `PUT /api/me/password` (current password
  required), and admins set a new one for another user with `PUT /management/users/{username}/password`. A change
  or reset ends every JWT issued to that user before it (REST, web console and Flight). The metadata column
  `opencanard_users.password_changed_ms` is added at the first start.

- Result size limits (#27): new settings `max_result_rows` and `max_result_mb` (properties `query.max.result.rows`,
  `query.max.result.mb`; Administration › DuckDB settings) stop an Arrow Flight or Flight SQL result that goes over
  them with `RESOURCE_EXHAUSTED` and a clear message. Results of OpenCanard's own Flight protocol now take their Arrow
  memory from the server's allocator (bounded by `arrow.memory.mb`) and release it when they end; before, each one
  used an unbounded allocator that was never closed.

### Development
- Unit tests (#25): JUnit 5 and JaCoCo in the build; `mvn verify` (now what CI runs) tests JWT verification (forged,
  `alg: none`, expired, wrong issuer, missing claims, key files), Flight authentication (Basic, issued bearer, JWT,
  every refusal), the REST access rules (401 / 403 on every `/management/*` route, logins on `/api/*`), roles and
  privileges, the DuckDB sandbox, `SecretBox`, `StorageValidator`, `SqlSplitter` and `UsernameValidator`, and fails
  below a minimum coverage for the `auth`, `user` and `rest` packages.

### Operations
- Load and soak test (#33): `integration-tests/load/load_test.py` runs many concurrent ADBC and Flight clients with
  connection churn over small and large results, samples the server's memory, file descriptors, threads and
  `/metrics`, and fails on errors or file-descriptor growth; CI runs a 30-second version. Sizing guidance in
  `docs/deployment.md`. Each statement no longer creates an Arrow allocator that is never closed.
- Observability (#29): `GET /metrics` in the Prometheus text format (queries by protocol and status, a latency
  histogram, running queries, sign-ins, Arrow allocator memory, JVM and process metrics), readable by admins or with
  `metrics.token`; `GET /ready` for readiness next to `/health`; and an audit log, `logs/audit.log`, with one JSON
  line per sign-in, change through the REST API, shutdown and query (`audit.query.text`: off, truncated, full). See
  `docs/monitoring.md`. **Upgrade note:** copy the new `Audit` appender and `opencanard.audit` logger from the
  shipped `conf/log4j2.xml` into an existing one, or the audit events go to the server log.

### Web console
- **Options › Preferences** (#45): a pop-up to change your password and pick the appearance (*Light*, *Dark* or
  *Same as system*). **Administration › Users** has a **Password** button to reset another user's password.
- **Options › TPCH Generator** (#49): fills one of the user's own databases with the TPC-H tables (`CALL dbgen`),
  in the schema `tpch` by default. Enabled only when the `tpch` extension is loaded for the user and the user is
  neither read-only nor an admin (the metadata database is only for admin purposes). New setting
  `tpch_max_scale_factor` (`tpch.max.scale.factor`, default 10; 0 turns the generator off). API: `GET` and
  `POST /api/tpch`.

### Build and supply chain
- CI supply-chain checks (#31): Dependabot opens weekly update PRs for Maven, GitHub Actions, the Docker base
  images and the Python requirements; `osv-scanner` checks the dependencies and Trivy the built Docker image for
  known vulnerabilities, failing on HIGH or CRITICAL; CodeQL scans the Java and Python code. Results appear in the
  repository's Security tab. Each release also publishes a CycloneDX SBOM.
- The Python clients for the integration tests are pinned in `integration-tests/flight-sql/requirements.txt`.
- Dependency updates: Apache Arrow 20.0.0, Log4j 2.26.1, Javalin 7.3.0, DuckDB JDBC 2.0.1.0, Spring Security Crypto
  7.2.1 (fixes CVE-2025-22228) and Jackson 2.23.0 for every module through the Jackson BOM (databind was 2.17.0,
  with several HIGH advisories). The Docker image installs the latest Ubuntu security updates at build time.
  **Upgrade note:** an `OPENCANARD_ADMIN_PASSWORD` over 72 bytes now stops the first start with a clear error
  (BCrypt used to cut it to 72 bytes without saying so). A Flight login with a password over 72 bytes is refused
  as a wrong password.

## [0.1.0] - 2026-12-11

First release.

### Querying
- DuckDB behind an Apache Arrow Flight endpoint, with results streamed as Arrow record batches.
- Arrow Flight SQL: ADBC, the Flight SQL JDBC and ODBC drivers connect directly, with prepared statements,
  parameters, updates and catalog metadata.
- OpenCanard's own Flight protocol (the Flight command is the SQL text), for PyArrow Flight code and the bundled
  JDBC driver.
- One DuckDB database per user.
- S3-compatible storages per user, with secret keys encrypted in the metadata database, bucket browsing and a
  connection test.

### Users and security
- Users, roles and the `READ_ONLY` privilege, managed in the web console or the REST API; bcrypt-hashed passwords.
- Basic credentials and Bearer tokens on the Flight port; JWT login on the REST API. The JWT signing key is
  generated per installation (`metadata/jwt.key`) or set with `OPENCANARD_JWT_SECRET`.
- Management endpoints, including shutdown, require the `admin` role.
- TLS through a reverse proxy, with documented nginx configurations for gRPC and HTTPS.

### Web console
- SQL editor with query history, running queries (with kill), S3 storages, and an administration area for users,
  roles and privileges.
- Administration pages (users, roles, DuckDB settings, extensions) open as closable tabs next to the query panel
  instead of pop-up windows (#40).
- **Options** menu for every user (#41): **Shell** opens more query tabs, each with its own SQL, result and running
  query; **Load Extensions** (admins included, in the metadata database) replaces the Extensions button and the Load
  button of Administration › Install Extensions. The first query tab is now **Shell 1**, like the others, and **Running
  queries** moved from the editor toolbar to the **Options** menu.
- Table details (#43): a magnifier next to the play button of each table and view (structure tree and External
  Sources) opens a tab with its schema, type, description (`COMMENT ON TABLE`), creator, creation and last change
  dates, and its columns with type and description (`COMMENT ON COLUMN`). DuckDB keeps no creator nor dates, so
  OpenCanard records them in `opencanard_table_history` for the statements run through the console, Arrow Flight and
  Arrow Flight SQL; tables created or changed before, or outside OpenCanard, show *Not recorded*.
- **Running queries** opens as a tab next to the Shell tabs instead of a popup, refreshed while it is in front (#42).

### Clients and deployment
- JDBC driver (`opencanard-jdbc-driver-0.1.0-all.jar`) with TLS options, and a DBeaver plugin.
- Server distribution zip with start scripts, a Docker image, and a systemd install script for Red Hat family
  distributions.
- REST API documented with OpenAPI and Swagger UI.
- Python and Java samples.

### Known limitations
See [docs/authentication.md](docs/authentication.md#known-limitations): no native TLS (#10), no SQL sandbox
for client queries (#13), Flight bearer tokens kept in memory, and no way to change a password except in SQL.

[0.1.0]: https://github.com/davidfercas/opendcanard/releases/tag/v0.1.0
