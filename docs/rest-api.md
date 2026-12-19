# REST API

OpenCanard ships a small REST API for health checks and administration. It listens on
`opencanard.rest.port` (default `8084`), over HTTPS when `tls.enabled=true` and plain HTTP otherwise — see
[Authentication and security](authentication.md#tls).

The API is documented with OpenAPI. The server registers the Javalin OpenAPI and Swagger plugins, so
a Swagger UI and the OpenAPI document are served by the running server. They are expected at the
plugins' default paths, `/swagger` and `/openapi`; these paths were taken from the plugin defaults and
not checked against a running instance.

## Endpoints

| Method | Path | Auth | Description |
| --- | --- | --- | --- |
| `GET` | `/health` | none | Returns `{"status": "UP", "engine": "DuckDB"}`. |
| `POST` | `/api/login` | none | Exchanges a username and password for a JWT. |
| `GET` | `/management/databases` | admin | Lists the databases attached to the DuckDB engine (`PRAGMA show_databases`). |
| `GET` | `/management/schemas` | admin | Lists the schemas of the engine (rows of `duckdb_schemas()`). |
| `GET` | `/management/users` | admin | Lists users: `username`, `roles`, `protected` (the built-in admin user), `created_at`, `databases` (the files registered in `opencanard_databases`), `privileges` (granted to the user) and `effectivePrivileges` (also those of its roles). Password hashes are not returned. |
| `POST` | `/management/users` | admin | Creates a user and the user's own DuckDB file, see [Creating a user](#creating-a-user). |
| `PUT` | `/management/users/{username}/roles` | admin | Replaces the roles of a user, see [Roles](#roles). |
| `PUT` | `/management/users/{username}/password` | admin | Sets a new password for another user, see [Changing a password](#changing-a-password). |
| `DELETE` | `/management/users/{username}` | admin | Deletes a user and its database files, see [Deleting a user](#deleting-a-user). |
| `PUT` | `/api/me/password` | any | Changes your own password, see [Changing a password](#changing-a-password). |
| `GET` | `/management/roles` | admin | Lists roles: `name`, `description`, `users` (how many have it), `privileges`, `builtIn`. |
| `POST` | `/management/roles` | admin | Creates a role, see [Roles](#roles). |
| `PUT` | `/management/roles/{name}` | admin | Changes the description and the name of a role. |
| `DELETE` | `/management/roles/{name}` | admin | Deletes a role and removes it from its users. |
| `GET` | `/management/privileges` | admin | Lists the privileges that can be granted: `name`, `description`. See [Privileges](#privileges). |
| `PUT` / `DELETE` | `/management/users/{username}/privileges/{privilege}` | admin | Grants / revokes a privilege on a user. |
| `PUT` / `DELETE` | `/management/roles/{name}/privileges/{privilege}` | admin | Grants / revokes a privilege on a role. |
| `GET` | `/management/settings` | admin | Lists the server-wide resource settings. See [Server settings](#server-settings). |
| `PUT` | `/management/settings` | admin | Changes server settings. |
| `GET` | `/management/extensions` | admin | Lists the DuckDB extensions. See [Extensions](#extensions). |
| `PUT` | `/management/extensions/{name}` | admin | Installs an extension. |
| `DELETE` | `/management/extensions/{name}` | admin | Uninstalls an extension (removes its file). |
| `POST` | `/management/extensions/{name}/load` | admin | Loads an installed extension in the metadata database, until the server restarts. |
| `POST` | `/management/shutdown` | admin | Stops the server process immediately. |

Error responses: `401` for missing or invalid credentials, `403` when the `admin` role is required and
missing, `400` for invalid input, `409` when something already exists, `500` for database errors.

## Authentication

### Login

```bash
curl -s -X POST http://localhost:8084/api/login \
  -H 'Content-Type: application/json' \
  -d '{"username": "admin", "password": "change-me"}'
```

```json
{ "token": "<JWT>" }
```

The token is a JWT signed with HS256 and valid for one hour (`jwt.expiry.minutes`). It carries the claims `username` and
`roles`.

### Calling management endpoints

Send either the JWT or HTTP Basic credentials on every request to `/management/*`:

```bash
TOKEN=<JWT from /api/login>

curl -s http://localhost:8084/management/databases -H "Authorization: Bearer $TOKEN"

curl -s http://localhost:8084/management/users -u admin:change-me
```

## Creating a user

```bash
curl -s -X POST http://localhost:8084/management/users -u admin:change-me \
  -H 'Content-Type: application/json' \
  -d '{"username": "david", "password": "s3cret", "roles": ["user", "analyst"]}'
```

```json
{ "username": "david", "roles": ["analyst", "user"], "database": "david.duckdb" }
```

| Field | Rules |
| --- | --- |
| `username` | 1 to 64 characters: letters, digits, `_` and `-`; must start with a letter or digit. It is also the file name of the user's database, so dots, slashes, spaces and Windows device names (`CON`, `NUL`, `COM1`...) are rejected. |
| `password` | Required, at most 72 bytes (the limit of bcrypt). Stored as a bcrypt hash. |
| `roles` | Names of existing roles. Optional, default `["user"]`. A single `"role": "..."` (earlier versions) is still accepted. |

The call returns `201` and creates three things: the user's own empty DuckDB file
`data/users/<username>.duckdb`, a row in `opencanard_databases` (login, database name, file, creation date) and a
row in `opencanard_users` with its roles. If one of them cannot be created the others are removed again. It returns
`409` if the user exists, or if a file `data/users/<username>.duckdb` is already there (for example left over
from an interrupted creation: it is never overwritten, remove it first if it is not in use).

### Deleting a user

```bash
curl -s -X DELETE http://localhost:8084/management/users/alice -u admin:change-me
# {"username": "alice", "removedFiles": ["alice.duckdb"]}
```

The call closes and removes from `data/users/` every DuckDB file registered for the login in
`opencanard_databases` (and `<username>.duckdb` if it is there), with its `.wal`; then it deletes the login's rows
in `opencanard_databases`, `opencanard_storages`, `opencanard_user_roles` and `opencanard_users`. The files go first: if one cannot be removed
(on Windows, for example, while a query still holds it open) the call answers `500` and the user is kept, so it
can be retried. It answers `404` if the user does not exist and `400` for the built-in admin user (`admin.user`),
which nobody can delete, or for the caller's own account.

Bearer tokens are checked against the users table on every call: a deleted user's token stops working at once,
and a token issued to an admin stops granting the admin role as soon as the user loses it.

### Changing a password

Every user changes their own password with the current one. The answer carries a new token: the one used for the
call stops working with the change.

```bash
curl -s -X PUT http://localhost:8084/api/me/password -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"currentPassword": "change-me", "newPassword": "s3cret-and-long"}'
# {"token": "<new JWT>"}
```

An admin sets a new password for another user, without knowing the old one:

```bash
curl -s -X PUT http://localhost:8084/management/users/alice/password -u admin:change-me \
  -H 'Content-Type: application/json' -d '{"password": "temporary-pass"}'
# {"username": "alice"}
```

Both use the rules of user creation (not empty, at most 72 bytes). `/api/me/password` answers `400` for an invalid
new password or one equal to the current, and `403` when the current password is wrong. The admin call answers
`400` for an invalid password or the caller's own account (use `/api/me/password`), `403` without the `admin`
role and `404` for an unknown user.

After either call, every JWT issued to that user before is refused (`401`) on the REST API and on the Flight port.

### Roles

```bash
# create, rename (it stays on its users) and delete a role
curl -s -X POST http://localhost:8084/management/roles -u admin:change-me \
  -H 'Content-Type: application/json' -d '{"name": "analyst", "description": "Reports"}'
curl -s -X PUT http://localhost:8084/management/roles/analyst -u admin:change-me \
  -H 'Content-Type: application/json' -d '{"name": "analysts", "description": "Reporting team"}'
curl -s -X DELETE http://localhost:8084/management/roles/analysts -u admin:change-me

# give a user one or more roles (replaces the ones it had)
curl -s -X PUT http://localhost:8084/management/users/david/roles -u admin:change-me \
  -H 'Content-Type: application/json' -d '{"roles": ["user", "analyst"]}'
```

- Role names: 1 to 64 characters, letters, digits, `_`, `-` and `.`, starting with a letter or digit.
  Descriptions: at most 256 characters.
- `admin` and `user` are built in: deleting or renaming them answers `400`; their description can change.
- A user needs at least one role, and every role must exist (`400` otherwise). The built-in admin user always
  keeps `admin`, and nobody can remove `admin` from their own account (`400`).
- A user that stops being an admin starts working on its personal database, created then if it has none.

### Privileges

Privileges are granted to a user or to a role; a user has a privilege when it was granted to it or to one of its
roles: `READ_ONLY` and `LOAD_EXTENSIONS` (see [Privileges](authentication.md#privileges)).

```bash
# grant READ_ONLY to a user, then revoke it
curl -s -X PUT    http://localhost:8084/management/users/david/privileges/READ_ONLY -u admin:change-me
curl -s -X DELETE http://localhost:8084/management/users/david/privileges/READ_ONLY -u admin:change-me
# every user with the role analyst becomes read-only
curl -s -X PUT    http://localhost:8084/management/roles/analyst/privileges/READ_ONLY -u admin:change-me
```

- Users answer `{"username", "privileges", "effectivePrivileges"}`, roles `{"name", "privileges"}`. Granting a
  privilege that is already there, or revoking one that is not, changes nothing and still answers `200`.
- `400` for an unknown privilege, `404` for an unknown user or role.
- Revoking from a user only removes the direct grant: a privilege that comes from a role stays until it is revoked
  from the role (or the role from the user).
- Renaming a role keeps its privileges; deleting a role or a user removes its grants.
- `GET /api/session` tells the caller whether its database is read-only (`readOnly`).

### Server settings

Resource limits for every user: DuckDB memory, threads and temporary directory of each database, the query timeout
and the number of queries that may run at once. See [Resource limits](configuration.md#resource-limits).

```bash
curl -s http://localhost:8084/management/settings -u admin:change-me
# {"settings": [{"name": "memory_limit", "group": "DuckDB", "value": null, "effective": "", "source": "default",
#                "default": "80% of the RAM", ...}, ...]}

# 4 GB and 4 threads per database, queries stop after 10 minutes, at most 3 at once per user
curl -s -X PUT http://localhost:8084/management/settings -u admin:change-me \
     -H 'Content-Type: application/json' \
     -d '{"values": {"memory_limit": "4GB", "threads": 4, "query_timeout_seconds": 600, "max_queries_per_user": 3}}'

# back to opencanard.properties or the default
curl -s -X PUT http://localhost:8084/management/settings -u admin:change-me \
     -H 'Content-Type: application/json' -d '{"values": {"memory_limit": ""}}'
```

- Each setting comes back with `value` (set from the console, or `null`), `effective` (in force; `""` means the
  default), `source` (`console`, `properties` or `default`), `property` / `propertyValue` (its key in
  `opencanard.properties`), `default`, and for numbers `min` / `max`.
- All values are checked before anything is saved; one invalid value (an unknown setting, a size DuckDB does not
  accept, a number out of range, a directory the server cannot create) answers `400` and changes nothing.
- The answer to `PUT` carries `warnings`: databases that could not take the new values while open, and take them when
  they are next opened.

### My extensions

For a non-admin user with the privilege `LOAD_EXTENSIONS`: which installed extensions are loaded in its own database.
Other users get `403`.

```bash
curl -s http://localhost:8084/api/extensions -u david:secret
# {"extensions": [{"name": "tpch", "description": "...", "version": "...", "builtIn": false,
#                  "loaded": false, "enabled": false}, ...]}

curl -s -X PUT    http://localhost:8084/api/extensions/tpch -u david:secret   # LOAD now and on every connection
curl -s -X DELETE http://localhost:8084/api/extensions/tpch -u david:secret   # stop loading it
```

- Only installed extensions are listed (see [Extensions](#extensions)); `404` for any other name, `400` for a
  built-in one (always loaded).
- `enabled` extensions are loaded when the user's database is opened, before the sandbox locks it. `PUT` and `DELETE`
  open the database again with the new list and answer the extension as it is then. When queries of the user are
  still running, the change is saved and applies once they finish: the answer has `pending`. When DuckDB could not
  load an enabled extension, it has `warning`.

### Extensions

```bash
curl -s http://localhost:8084/management/extensions -u admin:change-me
# [{"name": "tpch", "installed": false, "loaded": false, "version": null, "installPath": "",
#   "installMode": "NOT_INSTALLED", "description": "...", "builtIn": false, "removable": false}, ...]

curl -s -X PUT    http://localhost:8084/management/extensions/tpch -u admin:change-me   # INSTALL tpch
curl -s -X DELETE http://localhost:8084/management/extensions/tpch -u admin:change-me   # remove its file
```

- The list is `duckdb_extensions()` of the metadata database: `installed` holds for every database of the server
  (the files are in DuckDB's extension directory, `~/.duckdb/extensions` of the user running the server unless
  `extension_directory` is set); `loaded` is for the metadata database.
- `PUT` runs `INSTALL <name>`, which downloads the extension: `400` with DuckDB's message when it cannot (for example
  without access to extensions.duckdb.org). Installing an installed extension does nothing.
- `DELETE` removes `<name>.duckdb_extension` (and its `.info`) from the extension directory, since DuckDB has no
  `UNINSTALL`. `400` for a built-in extension or a file outside the extension directory. A database that has the
  extension loaded keeps it until it is closed.
- Both answer the extension as the list shows it; `404` for a name DuckDB does not know.
- Installing an extension does not load it in the users' databases: they still run `LOAD <name>` (refused once the
  sandbox of #24 is in place).

## Notes and limitations

- `/management/shutdown` calls `System.exit(0)`: the process stops without waiting for running queries.
- Tokens are signed with the installation's own key. See [JWT signing key](authentication.md#jwt-signing-key).
- Login and the management calls read the users table in the metadata database. The server creates it
  with the first admin user on the first start. See [Creating users](authentication.md#creating-users).

## Code layout

All REST code is in the `io.opencanard.rest` package; `OpenCanardServer` only creates, starts and stops it.

| Class | Role |
| --- | --- |
| `RestApiServer` | Initializes Javalin: OpenAPI and Swagger plugins, TLS, port, start and stop. |
| `RestRoutes` | The route table: which URL goes to which handler. |
| `AuthMiddleware` | Basic / Bearer authentication for `/management/*` and `/api/*` (except `/api/login`). |
| `OpenCanardApiController` | Health, login, databases, schemas and shutdown. |
| `AccountController` | The signed-in user's own account (`/api/me/password`). |
| `AdminController` | Users, roles and privileges (`/management/users`, `/roles`, `/privileges`). |
| `SettingsController` | Server-wide resource settings (`/management/settings`). |
| `ExtensionsController` | Installing and loading DuckDB extensions (`/management/extensions`). |
| `UserExtensionsController` | The extensions a user loads in its own database (`/api/extensions`). |
| `ConsoleController` | The web console: session, catalog, queries and running queries. |
| `StorageController`, `SourcesController` | A user's S3 storages and database sources. |
| `TpchController` | Options › TPCH Generator (`/api/tpch`). |
| `LoginRequest`, `LoginResponse`, `ChangePasswordRequest`, `CreateUserRequest`, ... | Request and response bodies, for the OpenAPI document. |

To add an endpoint, add a handler method (with its `@OpenApi` annotation) to the controller of its area and
register it in `RestRoutes`.

## Console endpoints

The rest of `/api/*` (everything except `/api/login`) serves the [web console](web-console.md): `session`, `catalog`, `columns`, `table` (details of a table or view), `query`, `queries` (list and kill running queries), `tpch` (the TPCH Generator, see [Options](web-console.md#options)) and `storages` (the user's S3 storages, their bucket contents and a connection test). They
require a login of any role and run on the caller's own database.
