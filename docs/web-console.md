# Web console

OpenCanard serves a browser console on the REST port: the structure of your database on the left, a SQL
editor and the results on the right.

Open `http://localhost:8084/opencanard-console/` (`/` redirects there) and sign in with an OpenCanard user.

## What you can do

- **Browse the structure.** Databases, schemas, tables, views and indexes. Open a table to see its columns,
  types and primary key. `information_schema` and `pg_catalog` are listed in grey. The filter box narrows
  tables, views and indexes by name; the reload button re-reads the structure.
- **Run SQL.** Type in the editor and press `Ctrl+Enter` (`Cmd+Enter` on macOS) or **Run**. If text is
  selected, only the selection runs. Several statements separated by `;` run in order and the result of the
  last one is shown; if one fails, the ones before it have already run.
- **Kill a query.** While a query runs, **Kill** appears next to **Run** and stops it. The result panel then
  says *Cancelled*. In a script, the statements that ran before the killed one are not undone, and the ones
  after it do not run.
- **See the running queries.** **Options › Running queries** opens a tab with the queries that have not finished yet,
  with who started them, from where (the console or Arrow Flight, which includes Python, JDBC and DBeaver),
  when, for how long and their SQL. It refreshes every 2 seconds while the tab is in front and has a **Kill** button
  on each row.
  A normal user sees only their own queries; an **admin sees and can kill the queries of every user**.
- **Open more query tabs.** **Options › Shell** opens a new query tab (*Shell 2*, *Shell 3*, …) next to **Shell 1**,
  with its own editor and result: see [Options](#options).
- **Run a previous query.** **History** next to **Run** lists your last queries, newest first, with when
  they ran and how they ended (row count, message or *Failed*). Click one to put it in the editor, or its
  play button to run it straight away. Running the same SQL again moves it to the top instead of adding a
  copy. The list keeps `console.history.size` queries (10 by default, see below), is stored in this
  browser's `localStorage` per user name, and **Clear** empties it.
- **Open a table.** Double-click it, or use the play button that appears on the row, to run
  `SELECT * FROM schema.table LIMIT 100`.
- **See the details of a table.** The magnifier next to the play button opens a tab with the table or view: its
  catalog and schema, type, description, creator, creation date, last change (when and by whom) and its columns with
  their type and description. See [Table details](#table-details).
- **Read the results.** Column types are shown under the names, `NULL` is distinct from empty text,
  numbers are right-aligned. Copy or download the result as CSV.
- **Change the structure.** After `CREATE`, `DROP`, `ALTER` or any multi-statement script the tree reloads.
- **Clean start.** Signing in or out empties every panel and closes any open dialog and every Administration tab: no error, result, tree or External Sources message from the previous
  session (or the previous user) stays on screen, and a query still running when you signed out is ignored
  when it finishes.
- **Layout.** Drag the dividers (or focus one and use the arrow keys) to resize the panels. The theme button
  switches between light and dark; **Options › Preferences › Appearance** also offers *Same as system*, the
  default.
- **Change your password** in **Options › Preferences**, see [Options](#options).

## External Sources

The lower half of the left panel, **External Sources**, lists the sources of the signed-in user: S3 storages and
MySQL, PostgreSQL, SQLite and Delta Lake sources. Nobody sees another user's sources.

**Who can change them.** Adding, editing and removing sources (S3 included) needs the privilege
[`LOAD_EXTENSIONS`](authentication.md#privileges) and not `READ_ONLY`; admins can always manage their S3 storages.
Other users see their existing sources and keep using them, but the panel has no **Add source** button and no edit
or remove buttons for them.

**Add source** opens a form with a **Type**: *S3 storage* continues to the S3 form below; the other types are
described in [Database sources](#database-sources).

### S3 storage

| Field | Meaning |
|-------|---------|
| Name | Your label, unique among your storages. It cannot be changed afterwards. |
| Bucket, Region | Where the data lives. Region is required for AWS S3. |
| Folder | Optional. Only this folder of the bucket is used. |
| Access key ID, Secret access key | Optional. The credentials; the secret is stored encrypted and is never shown again. Leave both empty for a public bucket: its requests are sent unsigned. |
| Compatible services | Endpoint (`host:port`, no `http://`), URL style and https, for MinIO, Ceph or similar. Leave empty for AWS. |

Use the pencil to edit a storage (leave the secret empty to keep the current one, or empty both fields to make it
a public bucket) and the bin to remove it.
Removing a storage deletes its saved keys only, never the files in the bucket.

### Database sources

A MySQL, PostgreSQL, SQLite or Delta source is attached to your database under its **name**, which becomes a
catalog in SQL. It is browsed in the External Sources panel, not in the structure tree above it: open a source to see
its schemas (shown only when there are several), then its tables and views, then the columns of a table. Double-click
a table, or use its play button, to run `SELECT * … LIMIT 100`, or its magnifier to see its
[details](#table-details); the reload button next to the source reads its
structure again. The structure is read only when you open the source, so a slow remote database never delays the
structure tree.

```sql
SELECT * FROM sales.orders;              -- MySQL source "sales"
SELECT * FROM crm.public.customers;      -- PostgreSQL source "crm"
SELECT * FROM events;                    -- Delta source "events" (a single table)
```

| Type | Fields | Rules |
|------|--------|-------|
| MySQL | Host, Port (3306), Database, User, Password | Any host the server can reach. |
| PostgreSQL | Host, Port (5432), Database, User, Password | Any host the server can reach. |
| SQLite | Location: full path of the file on the server | Must be inside a folder of `sandbox.allowed.directories` ([Configuration](configuration.md)). |
| Delta Lake | Location: `s3://bucket/folder/table` | Must be inside one of your S3 storages (or an allowed folder). Always read-only. |

- **Name**: lower-case letters, digits and `_`, unique among your sources and S3 storages; not `main`, `memory`,
  `system`, `temp` nor your user name.
- **Read-only** (on by default): queries can read the source but not change it.
- **Password**: stored encrypted with the storage key and never shown again; leave it empty when editing to keep it.
- **Extension**: each type needs a DuckDB extension (`mysql_scanner`, `postgres_scanner`, `sqlite_scanner`,
  `delta`) that an admin installs in Administration › Install Extensions. The form says when it is missing; the source is
  saved but does not connect until it is installed. The server loads it for the source; the user does not need it
  in its own Extensions list.
- **Test connection** tries the values on a throwaway database without saving them.
- **When it applies**: sources are attached when your database is opened, before the
  [sandbox](authentication.md#duckdb-sandbox) locks it (after that, DuckDB refuses `ATTACH`). Adding, editing or
  removing a source reopens your database; when queries of yours are still running, the change is saved and applies
  once they finish. A source that cannot be attached (wrong password, host down, extension missing) shows its
  error in the panel; your database and your other sources still work.
- **ODBC** is not supported yet: DuckDB's ODBC extension has no `ATTACH` (see #39).
- Admins work on their own database like everyone else (#13). Only with `admin.database=metadata` do they work on
  the shared metadata database, add only S3 storages here and `ATTACH` other databases in SQL themselves.

### Browsing a bucket and testing a connection

Click a storage to open its bucket: folders and files appear under it, 200 per page (**Load more** gets the
next ones). Files show their size; hover for the full `s3://` path and the date. The play button on a `.parquet`,
`.csv`, `.tsv`, `.json`, `.jsonl` or `.ndjson` file (also with `.gz` or `.zst`) writes and runs a `SELECT` for it.
The reload button on each storage (next to edit and remove) lists its bucket again, including the folders you
had open.

**Test connection** in the form tries the values you typed without saving them and says what S3 answered, for
example `SignatureDoesNotMatch (check the secret access key and the region)`, `AccessDenied` or `NoSuchBucket`.
With the secret field empty on an existing storage, the saved secret is used. With both fields empty the bucket is
read anonymously; a bucket that does not allow public listing answers `AccessDenied`.

Listing needs the `s3:ListBucket` permission, which reading a known file does not. A key that can read files
but not list the bucket works in queries and shows `AccessDenied` in the tree. The server lists buckets itself
(a signed `ListObjectsV2` call), so this does not need DuckDB's `httpfs` extension, but the server must be able to
reach the endpoint. The server contacts whatever endpoint a user types, so on shared servers restrict outgoing
network access if that is a concern.

### Reading files from a storage

When you save, edit or remove a storage, and again every time you run a query or a JDBC or Flight client connects,
your storages are registered in DuckDB as temporary S3 secrets whose scope is `s3://bucket/folder/`. A path inside that scope uses the
endpoint, region, URL style and credentials of the storage:

```sql
SELECT * FROM read_csv_auto('s3://test/countries/countries.csv', all_varchar = true);
```

- You can have several storages. Each one is its own secret and the longest matching scope wins, so a folder
  storage can sit inside a whole-bucket one. Two storages cannot share the same bucket and folder, because a path
  could not tell them apart; the form refuses it.
- The path must start with the bucket (and the folder, if you set one). Anything outside the scope falls back to
  DuckDB's defaults, which means AWS, and fails with HTTP 403 for a bucket on MinIO.
- The first use installs the DuckDB `httpfs` extension, so the server needs internet access once. Without it
  the query fails with a message naming the extension.
- If DuckDB cannot register a saved storage (for example, `httpfs` cannot be downloaded), the storage is still
  saved and a red notice above the list gives the reason.
- Changes to a storage apply to the next query. DuckDB keeps secrets per database, so they are visible to
  every connection to that database: your own file (admins with `admin.database=metadata` share the metadata
  database).
- If the storage key changed and a secret cannot be decrypted, that storage is skipped and logged;
  edit it and enter the secret again.

## History size

`console.history.size` in `conf/opencanard.properties` sets how many past queries the console keeps for each
user. Default `10`, at most `100`; `0` hides **History**. The value reaches the page through
`GET /api/session` (`historySize`), so a restart of the server is enough to change it.

## Which database you work on

The same rule as Arrow Flight and the JDBC driver:

| User | Database |
|------|----------|
| any user, admins included | the file registered for the login in `opencanard_databases`, [sandboxed](authentication.md#duckdb-sandbox) (an admin without one gets it created) |
| role `admin` with `admin.database=metadata` | the metadata database (`metadata.duckdb`), unsandboxed |
| no registered file | refused: "No database is registered for '...'" |

Admins administer the server from the **Administration** menu; their SQL does not reach the metadata database
(#13), unless `admin.database=metadata` is set.

## Tabs

The pages of the **Options** and **Administration** menus, and the Shell tabs, open as **tabs** next to the **Shell 1**
tab, above the editor and the result, so the structure and External Sources panels stay on screen and you can go back
to your query without closing anything:

- choosing a page that is already open just brings its tab to the front, keeping what you typed in it;
- close a tab with its **×** button, a middle click, or <kbd>Delete</kbd> when the tab has the focus; closing the tab
  in front goes back to **Shell 1**, which cannot be closed;
- <kbd>←</kbd> / <kbd>→</kbd>, <kbd>Home</kbd> and <kbd>End</kbd> move between tabs when one has the focus;
- running a query from outside the editor (the tree, a sample) brings the query tab you used last to the front, and
  runs it there.

Short confirmations and per-row editors (deleting a user or a role, the **Roles** and **Privileges** of a row) still
open as small windows over the page.

## Options

Every user, admins included, has an **Options** drop-down at the top right of the console.

**Shell** opens a new query tab, *Shell 2*, *Shell 3* and so on: an editor and a result like the first tab, **Shell 1**, on the
same database. Every click opens another one. Each query tab keeps its own SQL, result, scroll position and running
query, so a long query can run in one tab while you work in another; its result waits in its tab. **Kill** stops the
query of the tab in front, and **Running queries** names the tab each of your queries runs in. Closing a Shell tab
cancels the query running in it. **History** and the **Row limit** are shared by all query tabs, and only the
**Shell 1**'s SQL is kept after reloading the page. Signing out closes every Shell tab but **Shell 1**, and numbering
starts again at *Shell 2*.

**Running queries** opens a tab, next to the Shell tabs, with the queries that have not finished yet (see
[What you can do](#what-you-can-do)) and a **Kill** button on each row. There is one such tab at most: choosing
**Running queries** again brings it to the front. The list refreshes every 2 seconds while the tab is in front, right
away when you come back to it, and stops refreshing when another tab is shown or the tab is closed.

**Load Extensions** lists the DuckDB extensions an admin installed, with a **Load** checkbox:

- users with the privilege [`LOAD_EXTENSIONS`](authentication.md#privileges): ticking one loads it in their own
  database right away and on every connection from then on, so it is there after every sign-in. Unticking stops
  loading it; DuckDB keeps it loaded until the database is next opened;
- users without the privilege: the tab says they need `LOAD_EXTENSIONS`, and the server refuses the calls;
- admins follow the same rules on their own database (#13). With `admin.database=metadata`, ticking one loads it in
  the metadata database until the server restarts (DuckDB cannot unload, so a loaded extension cannot be unticked).
  Admins install and remove extensions in **Administration › Install Extensions**.

**TPCH Generator** fills one of your databases with the eight TPC-H tables (`customer`, `lineitem`, `nation`,
`orders`, `part`, `partsupp`, `region`, `supplier`), using DuckDB's `CALL dbgen(...)`. The item is greyed out, with
the reason underneath, unless:

- an admin installed the `tpch` extension (**Administration › Install Extensions**), and you loaded it in
  **Options › Load Extensions** (privilege `LOAD_EXTENSIONS`);
- your account is not read-only (`READ_ONLY`);
- you are not an admin working on the metadata database (`admin.database=metadata`), which is only for admin
  purposes;
- an admin has not turned the generator off (maximum scale factor 0).

The state is checked again every time you open the **Options** menu, so loading `tpch` enables it at once.

The pop-up asks for:

- **Target database**: one of your own DuckDB databases you can write to. External sources are not listed.
- **Schema**: `tpch` by default; it is created if missing.
- **Scale factor**: `0` creates the empty tables, `1` is about 250 MB on disk. The largest value is set by an admin in
  **Administration › DuckDB settings** (*TPC-H — Max. scale factor*, 10 by default).

`dbgen` does not clear tables that are already there. When the schema already has TPC-H tables, the pop-up lists them
and **Generate** stays disabled until you tick **Replace existing tables**, which drops them first. The generation
runs like a query: it shows in **Running queries**, **Kill** stops it, and the query timeout and other limits apply.
When it ends, the pop-up shows the time it took and the rows of each table, and the structure tree is refreshed.

**Preferences** opens a pop-up with two tabs:

- **Change password**: your current password and the new one twice. The new one follows the rules of user creation
  (at most 72 bytes). Your other sessions end, and every JWT issued to you before stops working; this console stays
  signed in.
- **Appearance**: *Light*, *Dark* or *Same as system*. It applies at once and is kept in this browser, like the
  theme button of the top bar.

## Administration (admins only)

Users with the role `admin` also see an **Administration** drop-down, whose pages open as [tabs](#tabs).

**Users** lists every user with its roles, database files and creation date, and lets the
admin:

- **create a user**: name, password and one or more roles (`user` is ticked by default). The user gets its own
  empty database file `data/users/<username>.duckdb`;
- **change the roles** of a user (**Roles** button). The built-in admin user always keeps `admin`, and you cannot
  remove `admin` from yourself, so those boxes are locked;
- **delete a user**: after a confirmation that lists the files involved, the user, its roles, its S3 storages and
  its database files in the data folder are removed. The built-in admin user has no Delete button, and your own
  account's is disabled; the server refuses both anyway;
- **reset a password** (**Password** button): a new password, typed twice. The user's open sessions end. Your own
  account's button is disabled: change your password in **Options › Preferences**;
- **grant or revoke privileges** (**Privileges** button): one checkbox per privilege, ticked to grant it and
  unticked to revoke it. A privilege the user also gets through one of its roles says so. The Roles column shows the
  user's privileges next to its roles (dimmed when they come from a role).

**Roles** creates a role (name and description), change it (**Edit**: description, and the name
for roles that are not built in) and delete it (it is removed from the users that have it). The built-in roles
`admin` and `user` cannot be renamed or deleted. Its **Privileges** button grants or revokes privileges for the
role: every user with the role has them.

There are two privileges, which apply to admins too on their own database; with `admin.database=metadata` they are
not applied to admins (see [Privileges](authentication.md#privileges)):

- **`READ_ONLY`**: the user's database is opened with `access_mode=READ_ONLY`, so queries can read but never change
  it. It applies from the user's next connection, and the console shows *Personal database (read-only)* to that user.
- **`LOAD_EXTENSIONS`** (*Load extensions*): the user chooses in **Options › Load Extensions** which installed
  extensions are loaded in their database (see [Options](#options)).

**DuckDB settings** sets resource limits for every user: memory limit, threads, temporary directory and its maximum
size (for each database: every user has their own), the query timeout, and how
many queries may run at once per user and in total. Leave a field empty to use the value of `opencanard.properties` or
the default, which the help under each field shows. Saved values apply to each user's database the next time it is
used, once its running queries finish (the sandbox locks an open database), and right away to the metadata database. See
[Resource limits](configuration.md#resource-limits).

**Install Extensions** lists every DuckDB extension (`duckdb_extensions()`) with whether it is installed and loaded in
the metadata database, its version and install path, and a filter box. Tick **Installed** to install an extension
(DuckDB downloads it from extensions.duckdb.org, so the server needs Internet access), untick it to remove its file.
Installed extensions are shared by every database of the server. Loading is done in
[**Options › Load Extensions**](#options): users with `LOAD_EXTENSIONS` load in
their own database (admins with `admin.database=metadata` in the metadata database), and a failure to load never keeps them out of it. Built-in extensions (`core_functions`, `icu`, `json`,
`parquet`) cannot be removed. See [Extensions](rest-api.md#extensions).

Users without the admin role never see the menu, and the server refuses its calls (`/management/users`,
`/management/roles`, `/management/settings`, `/management/extensions`) with `403` whatever the client sends. See [Roles](rest-api.md#roles) and
[Deleting a user](rest-api.md#deleting-a-user).

## Limits

- At most 1,000 rows come back by default. The **Row limit** list raises it to 100,000. Longer text is cut
  at 100,000 characters per cell; `BIGINT` values beyond 2^53 and `DECIMAL` values are sent as text so no digit is lost.
- An admin can set a query timeout and a maximum number of queries running at once (**Administration › DuckDB
  settings**). A query over the timeout is cancelled with a message that says so; one over the limit is refused.
- Killing interrupts DuckDB, which stops at its next check. That is almost immediate for scans and joins,
  but a slow S3 request already in progress can finish first.
- Arrow Flight runs each `SELECT` twice (once to get the schema, once to stream it), so a Flight query can
  show up twice in **Running queries**, one after the other.
- The session is a JWT valid for one hour by default (`jwt.expiry.minutes`), kept in the tab's `sessionStorage`. After it expires the
  console asks you to sign in again.

## Table details

The magnifier of a table or view (in the structure tree and in External Sources) opens a tab named after it, next to
the Shell tabs. Choosing the magnifier of the same table again brings its tab to the front and reloads it; the reload
button of the tab does the same, and **Select rows** runs `SELECT * … LIMIT 100` in the Shell tab used last. The tab
shows:

| Field | Where it comes from |
|-------|---------------------|
| Schema | catalog and schema of the table, as in `catalog.schema` |
| Creator, Created | who ran the `CREATE TABLE` / `CREATE VIEW`, and when |
| Last modified | when the table was last created, changed or filled, and by whom |
| Description | `COMMENT ON TABLE t IS '...'` (or `COMMENT ON VIEW`) |
| Columns | name (a key marks the primary key), type (with `NOT NULL`; hover for the default) and description from `COMMENT ON COLUMN t.c IS '...'` |

DuckDB keeps no creator nor dates for its tables, so OpenCanard records them itself, in the table
`opencanard_table_history` of the metadata database, when a statement runs successfully through the console, Arrow
Flight or Arrow Flight SQL:

- `CREATE [OR REPLACE] TABLE|VIEW` sets the creator and both dates (`CREATE ... IF NOT EXISTS` keeps an existing
  creator); temporary tables are not recorded;
- `INSERT`, `UPDATE`, `DELETE`, `MERGE`, `TRUNCATE`, `COPY ... FROM`, `ALTER` and `COMMENT ON` update the last change;
- `ALTER ... RENAME TO` keeps the creator under the new name, and `DROP` forgets the table.

Tables created before this was added, or changed in another way (a client opening the DuckDB file directly, the remote
database of an external source, a `WITH ... INSERT`), show *Not recorded* or an older last change. A statement in a
transaction that is rolled back afterwards is still recorded. Deleting a user forgets the history of its tables.

## API behind the console

All calls need `Authorization: Bearer <token>` (or Basic credentials) and appear in Swagger under **Console**.

| Method and path | Purpose |
|-----------------|---------|
| `GET /api/session` | login, whether it is an admin, which database, `historySize` |
| `GET /api/tpch` | TPCH Generator: `{"available", "reason", "maxScaleFactor", "defaultSchema", "tables", "databases": [{"name", "existing": {"<schema>": ["<table>", ...]}}]}` |
| `POST /api/tpch` | generate: `{"catalog", "schema", "scaleFactor", "replace", "queryId"}`; answers `{"catalog", "schema", "scaleFactor", "elapsedMs", "tables": [{"name", "rows"}]}`, `403` with the reason when not available, `409` with `existing` when TPC-H tables are there and `replace` is not set |
| `PUT /api/me/password` | change your password: `{"currentPassword", "newPassword"}`; answers `{"token"}`, the new token for this session |
| `GET /api/catalog` | databases, schemas, tables, views, indexes |
| `GET /api/columns?catalog=&schema=&table=` | columns of a table or view |
| `GET /api/table?catalog=&schema=&table=` | details of a table or view: `{"catalog", "schema", "name", "type": "TABLE" \| "VIEW", "comment", "columns": [{"name", "type", "nullable", "default", "primaryKey", "comment"}], "createdBy", "createdAt", "modifiedBy", "modifiedAt"}`; the dates are ISO-8601 instants, and the creator and dates are `null` when not recorded. 404 when there is no such table |
| `POST /api/query` | body `{"sql": "...", "maxRows": 1000, "queryId": "..."}`; `queryId` is optional (8 to 64 letters, digits or dashes) and lets the browser kill the query before the answer arrives |
| `GET /api/queries` | running queries: `{"allUsers": false, "queries": [{"id", "user", "source", "sql", "startedAt", "elapsedMs", "state"}]}`; `state` is `running` or `cancelling`. Admins get every user's queries |
| `POST /api/queries/{id}/cancel` | kill a query: 202 when sent, 404 when it is not running any more or belongs to another user (admins can kill any) |
| `GET /api/storages` | your S3 storages (never the secret) |
| `POST /api/storages` | add one |
| `PUT /api/storages/{name}` | change one; an empty `secretAccessKey` keeps the stored secret |
| `DELETE /api/storages/{name}` | remove one |
| `GET /api/storages/{name}/objects?path=&token=` | folders and files of the bucket, one level |
| `POST /api/storages/test` | try the values of a storage without saving; answers `{"ok": true, "message": "..."}` |
| `GET /api/sources/{name}/catalog` | schemas, tables and views of one source, in the shape of `/api/catalog` (409 when it is not attached); its columns come from `/api/columns?catalog={name}&schema=&table=`. `/api/catalog` leaves the sources out |
| `GET /api/sources` | your MySQL, PostgreSQL, SQLite and Delta sources (never the password), whether you may change them (`canManage`) and the types with whether their extension is installed |
| `POST /api/sources` | add one: `{"name", "type": "MYSQL", "host", "port", "database", "username", "password", "path", "readOnly"}` |
| `PUT /api/sources/{name}` | change one; an empty `password` keeps the stored one, `"clearPassword": true` removes it |
| `DELETE /api/sources/{name}` | remove one |
| `POST /api/sources/test` | try the values of a source without saving; answers `{"ok": true, "message": "..."}` |

`POST /api/query` answers:

```json
{ "columns": [{"name": "id", "type": "INTEGER"}], "rows": [[1]], "rowCount": 1, "truncated": false,
  "updateCount": -1, "statements": 1, "message": "1 row", "elapsedMs": 3 }
```

SQL errors return HTTP 400 with `{"error": "..."}`; a killed query returns 400 with
`{"error": "The query was cancelled.", "cancelled": true}`; a user without a database gets 403. Arrow Flight
clients get the status `CANCELLED` for a killed query.

A storage looks like this in responses (and in the body of POST and PUT, plus `secretAccessKey`):

```json
{ "name": "data-lake", "bucket": "company-data", "region": "eu-west-1", "endpoint": null, "urlStyle": "vhost",
  "useSsl": true, "pathPrefix": "raw/2026/", "accessKeyId": "AKIA...", "hasSecret": true, "anonymous": false,
  "url": "s3://company-data/raw/2026/", "createdAt": "2026-11-04 10:00:00", "updatedAt": "2026-11-04 10:00:00" }
```

Storage calls answer 400 for an invalid field (the message says which), 404 for an unknown name and 409 for a
name already in use. Adding, changing, removing and testing storages and sources answer 403 without
`LOAD_EXTENSIONS` or with `READ_ONLY` (`GET /api/session` tells the console in `manageSources`).

A source looks like this in responses; `status` is `attached`, `error` (with `error`) or `pending` (the database
was not opened with it yet), and a change answers `pending` with a note when running queries delay it:

```json
{ "name": "sales", "type": "MYSQL", "typeLabel": "MySQL", "extension": "mysql_scanner", "host": "db.example.com",
  "port": 3306, "database": "shop", "username": "reader", "path": null, "readOnly": true, "hasPassword": true,
  "status": "attached", "createdAt": "2026-12-06 11:00:00", "updatedAt": "2026-12-06 11:00:00" }
```

## Files

The page is plain HTML, CSS and JavaScript in `opencanard-server/src/main/resources/web/`, packaged in the
server jar. It loads nothing from the internet (the IBM Plex fonts are bundled), so it works on a
closed network.
