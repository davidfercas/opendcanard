# Security model

What OpenCanard protects, from whom, and what it relies on. It describes 0.2, with the issue that brought each
guarantee. For the mechanics (users, tokens, TLS, the sandbox) see [Authentication and security](authentication.md);
to report a problem, [SECURITY.md](../SECURITY.md).

## What is protected

| Asset | Where it lives |
| --- | --- |
| Users' data | One DuckDB file per user in `data/users/`, plus whatever their S3 storages and database sources point to. |
| Password hashes | `opencanard_users` in `metadata/metadata.duckdb` (bcrypt). |
| JWT signing key | `metadata/jwt.key`, or `OPENCANARD_JWT_SECRET` / `jwt.secret`. Whoever has it can sign in as anyone. |
| Storage encryption key | `metadata/storage.key`, or `OPENCANARD_STORAGE_KEY` / `opencanard.storage.key`. It decrypts the S3 and source secrets kept in the metadata database. |
| TLS private key | The file in `tls.keyFile`. |
| The host | The account the server runs as (`opencanard`), its files and network. |

The key files are created with owner-only permissions (`0600`). A backup of `metadata/` holds the password hashes
and both keys: protect it like the keys themselves, or keep the keys in the environment and out of the backup.

## Who is who

| Actor | Trusted to | Not trusted to |
| --- | --- | --- |
| **Anyone on the network** | reach the ports | anything without a password or a token. With TLS off they can read credentials and results on the wire. |
| **A signed-in user** | read and change its own database; use its own S3 storages and sources; run any SQL its sandbox allows | read or change another user's data, the metadata database, the keys or any server file; reach the network or the file system beyond its storages and `sandbox.allowed.directories`; change DuckDB settings or load extensions it was not given; use more memory, threads, time or result size than the admin allows |
| **A `READ_ONLY` user** | the same, read-only | change its database, or write files with `COPY ... TO` or `EXPORT DATABASE` (#13) |
| **An admin** | manage users, roles, privileges, settings and extensions; end anyone's sessions; stop the server | read password hashes or server files through SQL: admins query their own sandboxed database (#13), unless `admin.database=metadata` |
| **The operator** (root, or the `opencanard` account) | everything | — |

Admins are close to the operator in practice: they install DuckDB extensions (native code downloaded from
`extensions.duckdb.org`, which then runs inside the server process), set every user's resource limits, and create
and delete accounts. Give the role only to people you would trust with the server itself.

## What the server guarantees

- **Authentication on every call.** Every Flight call and every `/api/*` and `/management/*` request carries a
  password (`Basic`) or a signed JWT, checked on that call. The user must still exist, and a token issued before
  the user's last password change or "sign out everywhere" is refused (#28, #45). Roles are read from the database on
  every call, never from the token.
- **Brute force is slowed down.** Failed sign-ins lock the username and the address for a while, and an unknown user
  and a wrong password look the same, in answer and in timing (#26).
- **The sandbox.** A user's queries run in its own DuckDB instance, locked before the first query: no file outside
  its database, its S3 storages and `sandbox.allowed.directories`; no `ATTACH` of other files, no `http(s)://`, no
  `INSTALL`/`LOAD`, no persistent secrets, and a locked configuration. The server checks that the lock is in place
  before handing out a connection (#24).
- **Resource limits.** Memory, threads, temporary disk, query time, concurrent queries and result size are capped by
  the admin's settings (#27); Arrow buffers by `arrow.memory.mb`.
- **Secrets at rest.** S3 and source secrets are encrypted with AES-GCM under the storage key, bound to their owner
  and storage. Passwords are bcrypt hashes. Nothing sensitive is logged: no password, token or secret, in the server
  log or the audit log (#29).
- **Transport.** With `tls.enabled=true` both ports use TLS, optionally with client certificates on the Flight
  port (#10).

## What it does not guarantee

- **DuckDB itself.** The sandbox relies on DuckDB's own settings (`enable_external_access`, `allowed_directories`,
  `lock_configuration`). A bug in DuckDB that bypasses them is a bug in the sandbox; keep DuckDB updated.
- **Extensions.** A loaded extension is native code in the server process. `LOAD_EXTENSIONS` lets a user load only
  what an admin installed, but an installed extension is trusted.
- **What users reach on purpose.** A user's S3 storages, database sources and `sandbox.allowed.directories` are
  reachable for reading *and* writing (except for `READ_ONLY` users). Anything shared there is shared with every
  user who can reach it.
- **Denial of service by the network.** There is no rate limit on requests that carry valid credentials, and the
  server does not defend against floods; put it behind a firewall, VPN or proxy.
- **Availability of the metadata database.** It is a single DuckDB file; back it up (see [Deployment](deployment.md)).
- **Clear-text networks.** TLS is off by default.

## Where to start a review

`io.opencanard.auth` (token and password checks), `io.opencanard.rest.AuthMiddleware` and `RestRoutes` (which route
needs what), `io.opencanard.user.UserConnections` and `DuckDBSandbox` (which database a login gets and how it is
locked), `io.opencanard.query.RunningQueries` (limits), `io.opencanard.storage.SecretBox` (secrets at rest).
