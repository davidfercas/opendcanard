# Deployment

Two ways to run OpenCanard as a long-lived service: a systemd service on Red Hat family distributions,
or a Docker container.

> TLS is **off by default**. Before publishing ports `8815` and `8084` to networks you do not trust, set
> `tls.enabled=true` with a certificate, or put a TLS-terminating reverse proxy in front of them, see
> [TLS](authentication.md#tls).

Both need the admin credentials in `OPENCANARD_ADMIN_USER` and `OPENCANARD_ADMIN_PASSWORD`: the server
refuses to start without them, and uses them to create the first admin when the metadata database does not
exist yet. Then sign in to the web console with that user and create the other users there, see
[Authentication and security](authentication.md#creating-users).

## Red Hat, Rocky, AlmaLinux (systemd)

Files are in [`deploy/redhat/`](../deploy/redhat):

| File | Purpose |
| --- | --- |
| `install.sh` | Installs or upgrades OpenCanard from the distribution zip. |
| `opencanard.service` | systemd unit installed to `/etc/systemd/system/`. |

### Install

Build the distribution on any machine with JDK 17 and Maven, copy `opencanard.zip` and the
`deploy/redhat` directory to the server, then run as root:

```bash
mvn package
sudo deploy/redhat/install.sh opencanard-server/target/opencanard.zip
```

The script:

1. installs `java-17-openjdk-headless` and `unzip` with `dnf` if they are missing;
2. creates the system user `opencanard` (no login shell);
3. installs the server into `/opt/opencanard`;
4. installs the systemd unit, creates `/etc/sysconfig/opencanard` (mode `0600`) with the admin user `admin`
   and a random password, which it prints once, then enables the service and starts it (use `--no-start` to
   only enable it). On an upgrade the existing file is kept; the script warns if it has no admin credentials.

It does not open any firewall port. When you are ready, and only for trusted networks:

```bash
sudo firewall-cmd --permanent --add-port=8815/tcp --add-port=8084/tcp
sudo firewall-cmd --reload
```

### Operate

```bash
systemctl status opencanard
journalctl -u opencanard -f
sudo systemctl restart opencanard
```

| What | Where |
| --- | --- |
| Server configuration | `/opt/opencanard/conf/opencanard.properties` (restart after editing) |
| Heap size and JVM options | `/etc/sysconfig/opencanard` (`OPENCANARD_XMS`, `OPENCANARD_XMX`, `OPENCANARD_JAVA_OPTS`, `JAVA_HOME`) |
| Application log | `/opt/opencanard/logs/opencanard.log` |
| Databases | `/opt/opencanard/data`, `/opt/opencanard/metadata` |

### Upgrade

Run `install.sh` again with the new zip. `bin/` and `lib/` are replaced; `conf/`, `data/`, `metadata/`
and `logs/` are kept, and the service is restarted if it was running.

### Running the script by hand

The same `bin/start.sh` works without systemd (`/opt/opencanard/bin/start.sh`). It reads the same
`OPENCANARD_*` environment variables.

## Docker

The [`Dockerfile`](../Dockerfile) at the repository root builds the server inside a Maven container
(JDK 17) and copies the result into a slim `eclipse-temurin:17-jre` image. The server runs as the
non-root user `opencanard` (UID/GID `10001`).

```bash
docker build -t opencanard .

docker run -d --name opencanard \
  -p 8815:8815 -p 8084:8084 \
  -e OPENCANARD_ADMIN_USER=admin -e OPENCANARD_ADMIN_PASSWORD='change-me' \
  -v opencanard-data:/opt/opencanard/data \
  -v opencanard-metadata:/opt/opencanard/metadata \
  opencanard
```

| Item | Details |
| --- | --- |
| Ports | `8815` Arrow Flight, `8084` REST API. |
| Volumes | `/opt/opencanard/data`, `/opt/opencanard/metadata`, `/opt/opencanard/logs`. Keep at least the first two, or the databases (and the users) are lost with the container. |
| Memory | `-e OPENCANARD_XMX=4g` (default `2g`) and `-e OPENCANARD_XMS=1g` (default `512m`). Give the container more memory than the heap, for example `--memory 5g`. |
| Extra JVM options | `-e OPENCANARD_JAVA_OPTS="..."`. |
| Storage key | Generated in `/opt/opencanard/metadata/storage.key`, so the `opencanard-metadata` volume keeps it. To keep it elsewhere, pass `-e OPENCANARD_STORAGE_KEY=<passphrase>`. See [Configuration](configuration.md#storage-encryption-key). |
| JWT signing key | Generated in `/opt/opencanard/metadata/jwt.key`, so the `opencanard-metadata` volume keeps it and tokens survive a new container. To set it yourself, pass `-e OPENCANARD_JWT_SECRET=<at least 32 bytes>`. See [JWT signing key](authentication.md#jwt-signing-key). |
| Configuration | The defaults are baked into the image. To change them, bind-mount a directory containing `opencanard.properties` and `log4j2.xml` over `/opt/opencanard/conf`. Copy both files from `opencanard-server/src/conf/` first, because a mounted directory replaces the defaults. |
| TLS | Mount the certificate and key, for example `-v /etc/opencanard/tls:/opt/opencanard/conf/tls:ro`, readable by UID `10001`, and set `tls.*` in the mounted `opencanard.properties`. See [TLS](authentication.md#tls). |
| Health | The image has a `HEALTHCHECK` that calls `GET /health` on port `8084`, over HTTPS when TLS is on (without checking the certificate) and over HTTP otherwise. If you change `opencanard.rest.port`, override it. |

Notes:

- **Bind mounts and permissions.** The server writes as UID `10001`. With a host directory instead of a
  named volume, run `sudo chown -R 10001:10001 <dir>` first.
- **First start needs Internet access.** The server runs `INSTALL arrow;` and DuckDB downloads the
  extension into `/opt/opencanard/.duckdb`. It is downloaded again for every new container unless you
  also mount a volume there.
- **Do not switch the base image to Alpine.** DuckDB and Arrow ship glibc native libraries.
- On SELinux hosts (RHEL with Podman or Docker), add `:Z` to bind mounts, for example
  `-v /srv/opencanard/data:/opt/opencanard/data:Z`.
- Podman works with the same commands (`podman build`, `podman run`).

## Sizing and load

How much a server needs depends on how many users query **at the same time**, not on how many accounts exist.
These are the parts that grow with them:

- **DuckDB memory, per user database.** Every user has their own DuckDB database, opened as its own instance on the
  first query and kept open. Each can use up to `memory_limit` (default: 80 % of the RAM *each*), outside the Java
  heap. Set `memory_limit` so that *limit × users querying at once* fits the host next to the JVM, and `threads` so
  that the cores are shared; see [Resource limits](configuration.md#resource-limits). Watch the resident memory of
  the process (`rss_mb` in the load test, or the container's memory), not the heap.
- **Arrow buffers.** Results travel as Arrow batches from the server's allocator (for OpenCanard's own Flight protocol
  since #27), capped by `arrow.memory.mb`
  (default 512 MB) for every result at once. A full scan of a wide table by many clients at the same time needs
  more; a query that cannot get memory fails instead of taking the JVM down. Size it with
  `-XX:MaxDirectMemorySize` (`OPENCANARD_JAVA_OPTS`) at least as large.
- **Java heap** (`OPENCANARD_XMX`, default 2 GB): JDBC metadata, the web console's result pages (bounded by its row
  limit) and the server itself. It rarely needs more than 1–2 GB.
- **File descriptors.** Each open user database holds its file, its WAL and its temporary directory, and every
  client connection a socket. Allow at least `256 + 10 × users + 2 × concurrent connections` (`LimitNOFILE` in the
  systemd unit, `--ulimit nofile` for Docker).
- **Concurrency limits.** `max_queries_per_user` and `max_queries_total` stop a burst from piling up; queries over the
  limit are refused at once (`RESOURCE_EXHAUSTED`) rather than queued.

### Measuring a deployment

Run [`integration-tests/load/load_test.py`](../integration-tests/load/README.md) against a copy of the server with
the users, data and settings you expect, first as a load test (minutes, increasing `--users` until latency or errors
climb), then as a soak test (several hours) to look for leaks. In the samples it writes:

- `fds` and `threads` must level off once every test user's database is open; a steady climb is a leak;
- `rss_mb` grows while DuckDB fills its caches up to `memory_limit` per database, then levels off;
- `arrow_mb` (with `GET /metrics`) must come back near zero whenever `running` is zero;
- `heap_mb` saw-tooths with garbage collection and must not trend upwards.

Record the largest load that kept the p95 latency and the error rate acceptable, with the host size and the settings,
next to this section when you publish sizing for a release.
