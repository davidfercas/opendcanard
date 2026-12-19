# Authentication and security

> **Read this before exposing OpenCanard to a network.** OpenCanard is in early development. This
> page documents how authentication actually behaves in the current source code, including the gaps.

## Summary

| Area | Current behavior |
| --- | --- |
| Flight port (`8815`) — `Basic` credentials | Checked against the users table (bcrypt). |
| Flight port — `Bearer` token | The token issued after a successful `Basic` call, or the JWT of the REST login (signature, issuer, subject and expiry verified). Anything else is refused, and so is any token of a user that no longer exists. |
| Flight port — transport | gRPC over TLS with `tls.enabled=true`, optionally with client certificates (mutual TLS); plaintext gRPC otherwise. See [TLS](#tls). |
| REST API (`8084`) | Login returns a signed JWT; `/management/*` requires credentials or a JWT. HTTPS with `tls.enabled=true`, plain HTTP otherwise. |
| Query restrictions | Queries of non-admin users are [sandboxed](#duckdb-sandbox): they reach only the user's own database, its S3 storages and the directories of `sandbox.allowed.directories`. Users with the privilege [`READ_ONLY`](#privileges) also get a read-only database; everyone else can change its own database. |
| JWT signing secret | Random per installation (`metadata/jwt.key`), or set with `OPENCANARD_JWT_SECRET` / `jwt.secret`. See [JWT signing key](#jwt-signing-key). |

Until the gaps below are fixed, run OpenCanard only on a trusted network (loopback, a private network,
or with [TLS](#tls) turned on and a firewall or VPN for access control), and do not rely on it to keep
data away from other users of that network.

## Users

Users live in the table `main.opencanard_users` of the **metadata** database
(`metadata/metadata.duckdb`). A user can have several roles, see [Roles](#roles). The REST management
endpoints require the role `admin`, written
exactly like that in lowercase; no other role gives management access.

### Roles

Roles are kept in their own tables, also in the metadata database:

```sql
CREATE TABLE opencanard_roles(
    name        VARCHAR PRIMARY KEY,
    description VARCHAR NOT NULL DEFAULT ''
);

CREATE TABLE opencanard_user_roles(       -- which roles each user has
    username  VARCHAR NOT NULL,
    role_name VARCHAR NOT NULL,
    PRIMARY KEY (username, role_name)
);
```

- `admin` and `user` are built in: the server adds them at every start if they are missing, and they cannot
  be deleted or renamed (their description can change). `admin` gives the administration (users and roles) and
  the metadata database; `user` is the default role of a new user.
- Admins create, change and delete the other roles from the console (**Administration → Roles**) or the
  REST API, see [Roles](rest-api.md#roles). Renaming a role keeps it on every user that has it; deleting it
  removes it from them.
- The **built-in admin user** (`admin.user`) can never be deleted and always keeps the role `admin`; the server
  gives the role back at startup if it was removed by hand. Nobody can delete their own account or remove `admin`
  from themselves.

Earlier versions kept one role per user in a `role` column of `opencanard_users`. At the first start of this
version the server copies every value into `opencanard_user_roles` (adding any role that is not in
`opencanard_roles`) and drops the column.

### Privileges

Privileges are grants on top of the roles, kept in two more tables of the metadata database:

```sql
CREATE TABLE opencanard_user_privileges(  -- granted to one user
    username VARCHAR NOT NULL,
    privilege VARCHAR NOT NULL,
    PRIMARY KEY (username, privilege)
);
CREATE TABLE opencanard_role_privileges(  -- granted to every user with the role
    role_name VARCHAR NOT NULL,
    privilege VARCHAR NOT NULL,
    PRIMARY KEY (role_name, privilege)
);
```

A user has a privilege when it was granted to the user or to one of its roles. Admins grant and revoke them from
the console (the **Privileges** buttons of **Administration → Users** and **→ Roles**) or the REST API, see
[Privileges](rest-api.md#privileges). The tables are created at startup if missing. The list of privileges is
defined by the server (`io.opencanard.user.Privileges`):

- **`READ_ONLY`**: the user's database is opened with `access_mode=READ_ONLY`
  (`jdbc:duckdb:<file>;access_mode=READ_ONLY`), and the server checks in `duckdb_databases()` that DuckDB really
  opened it read-only before handing out a connection. Every statement that would change the database (`INSERT`,
  `UPDATE`, `DELETE`, `CREATE`, `DROP`, ...) fails, on the Flight port and in the console alike; databases
  `ATTACH`ed from that connection are read-only too. Reading S3 storages (`read_parquet('s3://...')`) and the directories of `sandbox.allowed.directories` (`COPY ... TO` there
  file) is not a database change and is not blocked.
  - It is read on every new connection, so a grant or a revoke applies from the user's next query. DuckDB fixes the
    access mode when it opens a file, so the server closes the file and opens it again with the new mode; that
    succeeds once the user's queries started before the change have finished, and until then a new connection is
    refused (never handed out with the old mode).
  - It is **not applied to admins**: they work on the metadata database, which the server keeps open read-write.
- **`LOAD_EXTENSIONS`** (*Load extensions*): the user chooses in the console's **Options › Load Extensions**
  which of the DuckDB extensions an admin installed are loaded in its database
  ([`/api/extensions`](rest-api.md#my-extensions)). The choice is stored in `opencanard_user_extensions`, and the
  server loads the chosen extensions when it opens the user's database, before the [sandbox](#duckdb-sandbox) locks it
  (afterwards DuckDB refuses `LOAD`), so they are there for every query from the console, Arrow Flight and Flight SQL,
  after signing in or after a restart.
  - Without the privilege (never granted, or revoked) nothing is loaded for the user, and its choices are kept for
    when it is granted again. They are removed when the user is deleted.
  - The list of extensions is part of how the database is opened, like the access mode: when it changes (one enabled
    or disabled, the privilege granted or revoked) the database is opened again on the user's next connection, once
    the queries it is running finish. That is also how an extension gets unloaded, which DuckDB cannot do in an open
    database.
  - It is **not applied to admins**: they install extensions in Administration › Install Extensions and load them in the metadata database from Options › Load Extensions.
  - Together with not having `READ_ONLY`, it also lets the user add, edit and remove its
    [External Sources](web-console.md#external-sources) (S3 storages and MySQL, PostgreSQL, SQLite and Delta
    sources). Without it the user keeps using its existing sources but cannot change them.

### Creating users

An admin creates users in the web console (**Administration → Users**) or through the REST API, see
[Creating a user](rest-api.md#creating-a-user). Each
user created that way also gets a personal database registered in `opencanard_databases`, see
[Per-user databases](#per-user-databases).
The sections below describe the first admin, and how to create users in SQL if you ever need to.

The first time the server starts without a `metadata/metadata.duckdb` file, it creates the file, the
table below and one admin user taken from `admin.user` / `admin.password` (the password is stored as a
bcrypt hash):

```sql
CREATE TABLE opencanard_users(
    username      VARCHAR PRIMARY KEY,
    password_hash VARCHAR NOT NULL,
    created_at    TIMESTAMP NOT NULL DEFAULT now(),
    password_changed_ms BIGINT   -- last password change or reset, epoch ms; NULL = never
);
```

Servers of earlier versions get the `password_changed_ms` column added at the next start.

If the file already exists, nothing is created or changed. To add more users, open the metadata
database with the [DuckDB CLI](https://duckdb.org/docs/installation/) and run:

```sql
INSERT INTO main.opencanard_users (username, password_hash, created_at)
VALUES ('someone', '<bcrypt hash>', now());
INSERT INTO main.opencanard_user_roles (username, role_name) VALUES ('someone', 'admin');
```

DuckDB allows only one process to open a database file for writing, so stop the server before running
the CLI against `metadata.duckdb`.

Generate the bcrypt hash with any bcrypt tool. Two examples:

```bash
# Python (pip install bcrypt)
python3 -c "import bcrypt; print(bcrypt.hashpw(b'change-me', bcrypt.gensalt(10)).decode())"

# Apache htpasswd
htpasswd -bnBC 10 "" 'change-me' | tr -d ':\n'
```

The server verifies passwords with Spring Security's `BCryptPasswordEncoder`, which accepts the
`$2a$`, `$2b$` and `$2y$` prefixes. Never store a plaintext password in the table.

## Per-user databases

The metadata database has a second table, `opencanard_databases`, which says which DuckDB file each login
connects to:

```sql
CREATE TABLE opencanard_databases(
    login         VARCHAR NOT NULL,
    database_name VARCHAR NOT NULL,     -- the login, for the default database
    duckdb_file   VARCHAR NOT NULL,     -- file name inside data/users/
    created_at    TIMESTAMP NOT NULL DEFAULT now(),
    PRIMARY KEY (login, database_name)
);
```

On every Arrow Flight call the server looks the caller up in this table and opens a connection to the
registered file (`data/users/<duckdb_file>`). Each call gets its own connection; the file is opened on the
first call and kept open until the server stops.

- **Admins** (role `admin`, including the admin created on the first start) do not use a personal database:
  their Flight calls run on the **metadata** database, so an admin can query `opencanard_users` and
  `opencanard_databases`. The roles are read from `opencanard_user_roles` on every call. Because that database holds
  the password hashes, admin Flight access is full read-write access to it.
- **Every other user** must have a row in `opencanard_databases`. A login without one, a missing file, or the
  unknown `Bearer` token is refused with an error. There is no shared database fallback.
- **Creating a user** through the REST API creates the file `data/users/<login>.duckdb`, the row in
  `opencanard_databases`, the row in `opencanard_users` and its roles, and removes whatever was created if one step
  fails. A user that loses the role `admin` gets its personal database at that moment if it has none.
- **At every start** the server checks the registry: each non-admin user without a row gets one (an existing
  `<login>.duckdb` is registered, otherwise an empty file is created and registered), and a registered file
  that does not exist is logged as an error. Look for `[user-db]` in the log. Users inserted by hand in SQL are
  therefore picked up at the next start.

## Arrow Flight port

Every Flight call must carry an `Authorization` header. Three forms are accepted:

- **`Basic <base64(user:password)>`** — the credentials are checked against the users table (bcrypt).
- **`Bearer <issued token>`** — every call that succeeds with `Basic` credentials gets
  `Authorization: Bearer <token>` back in its response headers, and the client may send that instead from then
  on. This is how Flight SQL clients (ADBC, the Flight SQL JDBC driver) work: they log in once with `Basic` and
  continue with the token. These tokens are random, kept in the server's memory only (a restart forgets them) and
  expire after one hour without use.
- **`Bearer <JWT>`** — the token returned by the REST `POST /api/login`. It must be signed with the server's key
  (HS256), come from issuer `opencanard`, name the user in `sub` and carry an `exp` that has not passed. The call
  runs as the user in `sub`.

Everything else is rejected with `UNAUTHENTICATED`: no header, another scheme, malformed `Basic` credentials, a
wrong password or unknown user (same message for both), an unknown random token, and a JWT that is forged,
unsigned (`alg: none`), malformed, expired, without `exp` or `sub`, or from another issuer. Whatever the form, the
user must still exist when the call is made: deleting a user ends its access at once, including through tokens
issued earlier. The same port serves both Arrow Flight SQL and OpenCanard's own protocol (see
[clients](clients.md)); authentication is the same for both.

Once authenticated, there is no per-statement authorization on the Flight port: every user can run any SQL
statement the DuckDB connection allows, including statements that modify data, unless it has the privilege
[`READ_ONLY`](#privileges), in which case its database is opened read-only.

## DuckDB sandbox

The database of every non-admin user is locked down when the server opens it, before any query runs (#24). Its
queries can reach:

- the user's own database file (and its temporary directory, for queries larger than memory);
- the S3 locations of the user's [storages](web-console.md#s3-storage) (`s3://bucket/` or `s3://bucket/folder/`; another bucket,
  or a bucket whose name only starts the same, is refused);
- the directories listed in `sandbox.allowed.directories` (see [Configuration](configuration.md)), the same for every
  user.

Everything else is refused with `Permission Error: ... file system operations are disabled by configuration`:
other files (`read_blob('metadata/jwt.key')`, `read_csv('/etc/passwd')`, `glob`), `ATTACH` of any other database
(the metadata database, another user's file, a new file), `COPY ... TO` and `EXPORT DATABASE` elsewhere,
`http(s)://` URLs, `INSTALL` and `LOAD` of extensions (the ones a user enabled with
[`LOAD_EXTENSIONS`](#privileges) are loaded before the lock), and persistent secrets. The user's
[database sources](web-console.md#database-sources) (MySQL, PostgreSQL, SQLite, Delta) are attached before the lock
too, so they work although `ATTACH` is refused afterwards. The configuration is locked
(`lock_configuration`), so a query cannot undo any of this, and the server checks the settings in
`duckdb_settings()` before handing out a connection: if they are not in place, the database is not opened.

Because the configuration is locked, user queries cannot change DuckDB settings either (`SET TimeZone`,
`SET threads`, ...); `USE` and `SET search_path` still work.

DuckDB fixes these settings when it opens the file. The server applies the admin's
[resource limits](configuration.md#resource-limits) and loads the user's extensions just before the lock. When a user
adds, changes or removes a storage or an extension, or an admin changes the resource limits, the server closes the
file and opens it again with the new values, once the user's queries started before have finished (until then the
change is saved, and the console reports that it is not applied yet).

Admins are not sandboxed: they work on the metadata database (see [Per-user databases](#per-user-databases)).

## TLS

TLS is **off by default**: the Flight port then speaks plain gRPC and the REST port plain HTTP, so credentials,
tokens and query results travel in clear text. Turn it on in the server itself, or put a reverse proxy that
terminates TLS in front of it.

### Native TLS

Set these in `conf/opencanard.properties` and restart:

```properties
tls.enabled=true
# PEM files; relative paths are inside conf/
tls.certFile=tls/fullchain.pem   # the server certificate first, then the intermediates
tls.keyFile=tls/privkey.pem      # unencrypted PKCS#8 key (BEGIN PRIVATE KEY)
```

Both ports then use the same certificate: the Flight port (`8815`) becomes `grpc+tls://` and the REST port
(`8084`) `https://`. Plain connections to either port no longer work. Let's Encrypt's `fullchain.pem` and
`privkey.pem` can be used as they are. A key in another format is refused at startup with the command that converts
it:

```bash
openssl pkcs8 -topk8 -nocrypt -in old-key.pem -out privkey.pem
```

For tests, a self-signed certificate for `localhost` is enough:

```bash
mkdir -p conf/tls
openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj /CN=localhost \
    -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" \
    -keyout conf/tls/privkey.pem -out conf/tls/fullchain.pem
```

The server checks the files when it starts and refuses to start, with a message naming the file, when one is
missing or unreadable, is not PEM, or when the key does not belong to the certificate. An expired certificate is
only logged as a warning. The log shows the certificate's subject and expiry at every start. The files are read
once: after renewing a certificate, restart the server.

| Property | Effect |
| --- | --- |
| `tls.rest.enabled=false` | Keeps plain HTTP on the REST port, for example when a proxy already serves the web console over HTTPS. The Flight port still uses TLS. |
| `tls.clientCaFile=tls/client-ca.pem` | Mutual TLS on the Flight port: a client must also present a certificate signed by one of the CAs in this file, before any user name, password or token is checked. The REST port does not ask for client certificates. |

Clients connect directly to the server:

| Client | Connection |
| --- | --- |
| ADBC (Python) | `grpc+tls://opencanard.example.com:8815`. For a private or self-signed CA, pass its PEM in `db_kwargs={"adbc.flight.sql.client_option.tls_root_certs": pem}`. With mutual TLS, add `adbc.flight.sql.client_option.mtls_cert_chain` and `adbc.flight.sql.client_option.mtls_private_key` (PEM text). |
| PyArrow Flight | `flight.FlightClient("grpc+tls://opencanard.example.com:8815", tls_root_certs=pem)`; with mutual TLS also `cert_chain=..., private_key=...`. |
| Arrow Flight SQL JDBC | `jdbc:arrow-flight-sql://opencanard.example.com:8815/?useEncryption=true` (the JVM trust store by default; `tlsRootCerts=/path/ca.pem` for a private CA; `clientCertificate=` and `clientKey=` for mutual TLS). |
| OpenCanard JDBC / DBeaver | `jdbc:opencanard://opencanard.example.com:8815/?useEncryption=true`, with the same `tlsRootCerts`, `clientCertificate` and `clientKey` options. |
| `OpenCanardClient` (test client) | `--tls`, `--tls-root-certs ca.pem`, `--client-cert cert.pem --client-key key.pem`. |
| Web console, REST API | `https://opencanard.example.com:8084/opencanard-console/` |

In Docker, mount the certificate files into the configuration directory, for example
`-v /etc/opencanard/tls:/opt/opencanard/conf/tls:ro` next to your `opencanard.properties` (see
[Deployment](deployment.md#docker)). They must be readable by UID `10001`.

The integration tests run every client above against native TLS and mutual TLS, and check that a missing file or
a key that does not match the certificate stops the server.

### Behind a reverse proxy

A proxy is the other option, for example to share port 443 with other services or to reuse its certificate
renewal. Keep `tls.enabled=false` and make OpenCanard listen only on the loopback interface:

```properties
# conf/opencanard.properties: both ports only reachable from the proxy on the same host
opencanard.host=127.0.0.1
```

With nginx (1.13.10 or later, for `grpc_pass`), one TLS port for Flight and one for the console and REST API:

```nginx
# Arrow Flight / Flight SQL: gRPC over TLS (HTTP/2) on 8816
server {
    listen 8816 ssl http2;            # nginx 1.25.1+: "listen 8816 ssl;" plus "http2 on;"
    server_name opencanard.example.com;
    ssl_certificate     /etc/ssl/opencanard/fullchain.pem;
    ssl_certificate_key /etc/ssl/opencanard/privkey.pem;

    client_max_body_size 0;           # no limit on uploads (DoPut, bulk ingest)
    grpc_read_timeout 1h;             # long-running queries and large results
    grpc_send_timeout 1h;

    location / {
        grpc_pass grpc://127.0.0.1:8815;
    }
}

# Web console and REST API: HTTPS on 443
server {
    listen 443 ssl;
    server_name opencanard.example.com;
    ssl_certificate     /etc/ssl/opencanard/fullchain.pem;
    ssl_certificate_key /etc/ssl/opencanard/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:8084;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-Proto https;
        proxy_read_timeout 1h;
    }
}
```

Any proxy that forwards gRPC (HTTP/2 to the backend) works the same way for the Flight port, for example Envoy,
Traefik or HAProxy; Caddy's `reverse_proxy h2c://127.0.0.1:8815` does too. A proxy that only speaks HTTP/1.1 to
the backend does not.

Clients then connect with TLS to the proxy, with the options listed above:

| Client | Connection |
| --- | --- |
| ADBC (Python) | `grpc+tls://opencanard.example.com:8816`. For a private CA, pass its PEM in `db_kwargs={"adbc.flight.sql.client_option.tls_root_certs": pem}`. |
| PyArrow Flight | `flight.FlightClient("grpc+tls://opencanard.example.com:8816")`, or with `tls_root_certs=pem`. |
| Arrow Flight SQL JDBC | `jdbc:arrow-flight-sql://opencanard.example.com:8816/?useEncryption=true` (the JVM trust store by default; `tlsRootCerts=/path/ca.pem` for a private CA). |
| OpenCanard JDBC / DBeaver | `jdbc:opencanard://opencanard.example.com:8816/?useEncryption=true`, with the same `tlsRootCerts=/path/ca.pem` option. |
| Web console, REST API | `https://opencanard.example.com/opencanard-console/` |

`disableCertificateVerification=true` exists in both JDBC drivers for tests; do not use it in production. The
integration tests check this setup: they put nginx with a self-signed certificate in front of the server and run
queries through it with ADBC and the OpenCanard JDBC driver.

When the proxy runs on another host, keep `opencanard.host=0.0.0.0` and use the firewall so that only the proxy
reaches ports 8815 and 8084. `opencanard.rest.host` sets the REST interface separately when needed.

## Brute-force protection

Every place that checks a password shares one limiter (#26): `POST /api/login`, `Basic` credentials on
`/management/*` and `/api/*`, and `Basic` on the Arrow Flight port. Failures on one count on the others.

- **Two counters**: failed sign-ins are counted per username and per client address. After
  `auth.max.failures` failures of one username (default 5), or `auth.max.failures.per.address` from one address
  (default 20), within `auth.lockout.minutes` (default 15), that username or address is **locked** for
  `auth.lockout.minutes`. While it is locked every sign-in is refused before the password is checked, even with the
  right one. A successful sign-in clears its username's counter, not its address's.
- **What the client sees**: the REST API answers `429 Too Many Requests` with a `Retry-After` header (seconds) and
  *"Too many failed sign-ins. Try again in N minutes."*; the Flight port answers `UNAUTHENTICATED` with the same
  message; the web console shows it on the sign-in page.
- **No user enumeration**: a wrong password and an unknown user get the same answer (`401` / *Login failure*), and take
  about the same time: for an unknown user the password is still checked against a dummy bcrypt hash. Lock-outs apply
  to unknown usernames too.
- **Log**: every failed and refused sign-in is logged as a warning with the username and the client address (never the
  password); look for `[auth]`. Usernames are logged without control characters.
- **Addresses**: on the Flight port, the address of the TCP connection. On the REST port, the same, unless
  `auth.trust.forwarded.for=true`, which takes the first `X-Forwarded-For` value: turn it on only behind a reverse
  proxy that sets that header, or every user behind the proxy shares the proxy's counter.
- **Trade-off**: anyone can lock a known username (for example `admin`) for `auth.lockout.minutes` by failing on
  purpose. Bearer tokens and sessions already open are not affected. Set `auth.max.failures=0` to rely on the
  per-address limit alone.
- The counters are in memory: a restart clears them, and several servers count separately.

### Password policy

Passwords set from the console or the REST API (new users, `PUT /api/me/password`, an admin's reset) must have at
least `password.min.length` characters (default 8) and at most 72 bytes (bcrypt's limit), and must not be the
bootstrap `admin.password` (`OPENCANARD_ADMIN_PASSWORD`) or one of the example passwords of the docs (`change-me`, ...).
Passwords already stored are not checked again: users with a shorter password keep signing in until they change it.

## REST API authentication

See [REST API](rest-api.md) for the endpoints. In short:

- `POST /api/login` exchanges a username and password for a JWT (HS256, valid for `jwt.expiry.minutes`, one hour by default; claims `iss`
  = `opencanard`, `sub` = the login, `iat`, `exp`, plus `username` and `roles` for clients that read them). The
  server only trusts `sub` and reads the roles from the database on every call.
- Everything under `/management/*` and `/api/*` requires either `Authorization: Basic ...` or
  `Authorization: Bearer <JWT>`. The same JWT also works on the Flight port.
- The tokens are signed with the installation's own key, see below.

## Changing a password

- Every user changes their own password in the web console (**Options › Preferences › Change password**) or with
  `PUT /api/me/password`, giving the current password.
- An admin sets a new password for another user in **Administration › Users** (**Password** button) or with
  `PUT /management/users/{username}/password`. Admins change their own password like everybody else, with the
  current one.
- The new password follows the [password policy](#password-policy) (at least `password.min.length` characters, default 8; at most 72 bytes) and is stored as a bcrypt hash.
- The time of the change is kept in `password_changed_ms`. Every JWT issued to the user before it is refused from
  then on, on the REST API, in the web console and on the Flight port. The console that made the change gets a
  new token and stays signed in.
- Basic credentials are checked on every call, so the old password stops working at once everywhere.

See [REST API](rest-api.md#changing-a-password) for the calls.

## JWT signing key

The key that signs and verifies the JWTs is the first of these that exists:

1. the environment variable `OPENCANARD_JWT_SECRET`;
2. the property `jwt.secret` in `opencanard.properties`;
3. the file `metadata/jwt.key`, created with 256 random bits and owner-only permissions on the first start.

A configured secret must be at least 32 bytes long, or the server refuses to start. Anyone who has the key can
forge a token for any user, including an admin, so keep it as private as the metadata database. Keeping it in
`metadata/` lets tokens survive restarts (in Docker that directory is a volume); for a stronger separation, set
the environment variable from a secret manager.

Changing the key (or deleting `metadata/jwt.key`) signs everybody out: every token issued before is refused,
and web console users have to sign in again. When several servers must accept each other's tokens, give them the
same `OPENCANARD_JWT_SECRET`.

## Known limitations

These are tracked here so they are not mistaken for features:

1. Flight bearer tokens are kept in memory; they are not shared between servers and do not survive a restart.
2. TLS is off by default, and the certificate files are read only at startup (a renewed certificate needs a
   restart). See [TLS](#tls).
3. Read-only is opt-in: only users with the privilege [`READ_ONLY`](#privileges) are limited, and even they can still  
write files with `COPY ... TO` and DuckDB keeps its access to the file system and the network (#13).
4. `POST /management/shutdown` only requires an authenticated user, not the `admin` role.
5. Read-only is opt-in: only users with the privilege [`READ_ONLY`](#privileges) are limited, and even they can still
   write files with `COPY ... TO` and DuckDB keeps its access to the file system and the network (#13).
6. A password change or reset does not end the random Flight bearer tokens handed out after a Basic login: they
   stay valid until they expire (an hour without use) or the server restarts (#28). JWTs are refused at once.
7. Admins are not sandboxed: their queries run on the metadata database with the file system access of the server
   process (#13).
