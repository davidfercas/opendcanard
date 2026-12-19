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

## Production checklist

Before a server holds real data or is reachable from a network you do not fully control. The trust model behind it is
in [Security model](security.md).

1. **TLS on both ports**: `tls.enabled=true` with a certificate from a CA your clients trust, or a TLS reverse proxy
   with both ports bound to `127.0.0.1` ([TLS](authentication.md#tls)). Plan the certificate renewal: the server
   reads it only at startup.
2. **Network**: publish only the ports clients need, through a firewall, security group or VPN. Nothing needs
   inbound access to the metadata or data directories.
3. **Secrets from the environment** or a secret manager, not from files in `conf/`: `OPENCANARD_ADMIN_PASSWORD`
   (a long random value; it only creates the first admin), `OPENCANARD_JWT_SECRET` (at least 32 random bytes, the
   same on every server behind a load balancer) and `OPENCANARD_STORAGE_KEY`. Without them the server creates
   `metadata/jwt.key` and `metadata/storage.key` with mode `0600`; then protect and back up those files.
4. **File permissions**: the install belongs to the `opencanard` account, `metadata/` and `data/` are not readable by
   anyone else (`chmod -R go-rwx`), and the TLS key is readable only by that account.
5. **Admins**: change the first admin's password after the first sign-in, give `admin` to as few people as possible,
   and give everyday accounts the `user` role (and `READ_ONLY` where they only read). Keep `admin.database` at its
   default.
6. **Resource limits** in Administration › DuckDB settings: `memory_limit` and `threads` per database sized for the
   users who query at once, a query timeout, `max_queries_per_user`, `max_queries_total` and the result limits.
   See [Sizing and load](#sizing-and-load).
7. **Brute-force protection** stays on (`auth.max.failures`, `auth.max.failures.per.address`); behind a reverse
   proxy set `auth.trust.forwarded.for=true` so addresses are the clients', not the proxy's.
8. **Monitoring**: scrape `GET /metrics` with `metrics.token`, alert on failed sign-ins, errors and memory, point
   the orchestrator's readiness check at `GET /ready`, and ship `logs/audit.log` to where it cannot be altered
   ([Monitoring and audit](monitoring.md)).
9. **Backups**: back up `metadata/` and `data/` regularly (with the server stopped, or from a file-system snapshot,
   since DuckDB files are open), keep the keys apart from the data, and test a restore.
10. **Updates**: follow the releases and [SECURITY.md](../SECURITY.md); read the upgrade notes in the CHANGELOG
    before upgrading.

### systemd example

`deploy/redhat/install.sh` already creates the account, the permissions and `/etc/sysconfig/opencanard` (mode
`0600`). Add the secrets there, and TLS and limits to `conf/opencanard.properties`:

```bash
# /etc/sysconfig/opencanard (0600, root:root; systemd reads it before dropping privileges)
OPENCANARD_ADMIN_USER=admin
OPENCANARD_ADMIN_PASSWORD=<long random value>
OPENCANARD_JWT_SECRET=<openssl rand -base64 48>
OPENCANARD_STORAGE_KEY=<openssl rand -base64 48>
OPENCANARD_XMX=4g
```

```properties
# /opt/opencanard/conf/opencanard.properties
tls.enabled=true
tls.certFile=/etc/opencanard/tls/fullchain.pem
tls.keyFile=/etc/opencanard/tls/privkey.pem
duckdb.memory_limit=4GB
duckdb.threads=4
query.timeout.seconds=900
query.max.per.user=4
query.max.total=32
query.max.result.rows=10000000
metrics.token=<openssl rand -hex 32>
```

```bash
sudo chmod -R go-rwx /opt/opencanard/metadata /opt/opencanard/data
sudo chown -R root:opencanard /etc/opencanard/tls && sudo chmod 0640 /etc/opencanard/tls/privkey.pem
```

### Docker example

```bash
docker run -d --name opencanard --restart unless-stopped \
  -p 8815:8815 -p 8084:8084 \
  --env-file /etc/opencanard/opencanard.env \
  --memory 6g -e OPENCANARD_XMX=2g \
  --ulimit nofile=65536:65536 \
  --read-only --tmpfs /tmp \
  -v opencanard-data:/opt/opencanard/data \
  -v opencanard-metadata:/opt/opencanard/metadata \
  -v opencanard-logs:/opt/opencanard/logs \
  -v opencanard-duckdb:/opt/opencanard/.duckdb \
  -v /etc/opencanard/conf:/opt/opencanard/conf:ro \
  -v /etc/opencanard/tls:/etc/opencanard/tls:ro \
  opencanard
```

- `/etc/opencanard/opencanard.env` (mode `0600`) holds the same `OPENCANARD_*` secrets as the systemd example; with
  Docker Swarm or Kubernetes, use their secrets instead.
- `/etc/opencanard/conf` holds `opencanard.properties` (as above) and `log4j2.xml`, copied from
  `opencanard-server/src/conf/`; the TLS files must be readable by UID `10001`.
- `--read-only` keeps the image itself unchanged: the server writes only to the volumes and `/tmp`.
