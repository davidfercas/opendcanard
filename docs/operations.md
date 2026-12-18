# Operations: backup, restore and upgrades

This page says what an OpenCanard installation keeps on disk, how to back it up and restore it, and what happens to
the metadata database when the server is upgraded or downgraded.

Paths are relative to the installation directory: `/opt/opencanard` with [`install.sh`](deployment.md#red-hat-rocky-almalinux-systemd)
and in the [Docker image](deployment.md#docker), the unzipped `opencanard/` folder otherwise. `data/` and
`metadata/` are the directories set by `data.dir` and `metadata.dir` (see [Configuration](configuration.md)).

## What to back up

| What | Where | Why |
| --- | --- | --- |
| Metadata database | `metadata/metadata.duckdb` (and `metadata.duckdb.wal` if present) | Users, password hashes, roles, privileges, the registry of user databases, S3 storages and sources (secrets encrypted), settings. |
| Storage key | `metadata/storage.key`, or wherever `OPENCANARD_STORAGE_KEY` / `opencanard.storage.key` come from (`conf/storage.key` on installations created by early versions) | Decrypts the S3 and source secrets kept in the metadata database. **A metadata backup without its key has unreadable secrets**: every storage and source must then be entered again. |
| JWT signing key | `metadata/jwt.key`, or `OPENCANARD_JWT_SECRET` / `jwt.secret` | Signs the login tokens. Without it a restored server makes a new key and every user logs in again; nothing else is lost. |
| User databases | `data/users/` (one or more `.duckdb` files per user, with their `.wal` files) | The users' own tables. |
| Analytics database | `data/opencanard.duckdb` (`opencanard.db`) | The server's main DuckDB database. |
| Configuration | `conf/opencanard.properties`, `conf/log4j2.xml`, the TLS certificate and key files | Not created by the server: keep them with the rest of your configuration management. |
| Copies made before upgrades | `metadata/backups/` | See [Upgrades](#upgrades). Optional, but they are what makes a downgrade possible. |

Not needed: `logs/`, and the spill directories of queries (`<file>.tmp` next to each database, or
`duckdb.temp_directory`).

The metadata database and the user databases refer to each other (`opencanard_databases` lists the user files), so
back them up together and restore them together.

Backups contain password hashes, encrypted secrets and the keys that decrypt them: store them with owner-only
permissions, and if you can, keep the key files in a different place than the database copies.

## Backing up

### Stop, copy, start (recommended)

DuckDB writes to a database file and its `.wal` file while the server runs, so a plain file copy of a running server
can be inconsistent. The simple and always-correct procedure is:

```bash
sudo systemctl stop opencanard            # docker stop <container>
sudo tar -C /opt/opencanard -czpf /backup/opencanard-$(date +%Y%m%d-%H%M%S).tar.gz metadata data
sudo systemctl start opencanard           # docker start <container>
```

Once the server has stopped, its files (the `.wal` files included) are a consistent copy. `tar -p` keeps the permissions (`storage.key` and `jwt.key` are
owner-only). With Docker, archive the `opencanard-metadata` and `opencanard-data` volumes, for example with a
throw-away container:

```bash
docker run --rm -v opencanard-metadata:/m:ro -v opencanard-data:/d:ro -v /backup:/backup alpine \
  tar -czpf /backup/opencanard-$(date +%Y%m%d-%H%M%S).tar.gz -C / m d
```

### Without stopping the server

OpenCanard has no online backup command yet. If the downtime of a stop is not acceptable, take an **atomic snapshot
of the file system** that holds both `metadata/` and `data/` (LVM, ZFS, Btrfs, or a cloud disk snapshot), then copy
the files out of the snapshot. A snapshot taken in one instant is equivalent to the server losing power at that
instant: DuckDB replays the `.wal` files when the copy is opened, so the transactions committed before the snapshot
are there. Snapshots of `metadata/` and `data/` taken at different moments can disagree with each other.

Copying the files of a running server with `cp`, `rsync` or `tar` is **not** a backup: test such a copy before you
rely on it, or don't make it.

## Restoring

1. Stop the server.
2. Move the current `metadata/` and `data/` aside (do not delete them until the restored server works).
3. Put back `metadata/` and `data/` from the same backup, with their owner (`opencanard`, UID `10001` in Docker) and
   permissions: `sudo chown -R opencanard:opencanard /opt/opencanard/metadata /opt/opencanard/data`.
4. Make sure the storage key is the one of that backup (`metadata/storage.key`, or the same
   `OPENCANARD_STORAGE_KEY`).
5. Start the server, sign in to the web console and check the users, their databases and an S3 storage.

The server version must be the one that made the backup or a newer one: see [Downgrades](#downgrades).

## Upgrades

### What happens to the metadata database

The metadata database carries a schema version: the table `opencanard_schema_version` has one row per migration
applied (number, description, time, server version), and the highest number is the version of the database.

At every start, before anything else uses the metadata database, the server compares that version with the one it
was built for:

- **Same version:** nothing to do.
- **Older version** (including `0`, a database made by OpenCanard 0.1.0, which had no version table):
  1. the database is checkpointed and copied to `metadata/backups/metadata-schema-v<old>-<yyyyMMdd-HHmmss>.duckdb`
     (owner-only permissions). If the copy cannot be written (disk full...), the server stops without migrating;
  2. the missing migrations run in order, each in its own transaction together with its row in
     `opencanard_schema_version`;
  3. if a migration fails, its transaction is rolled back: the database stays at the last migration that completed,
     the server stops, and the log names the migration, the error and the copy from step 1.
- **Newer version:** the database was upgraded by a newer OpenCanard. The server refuses to start and changes
  nothing. See [Downgrades](#downgrades).

The log shows each step, under `[metadata-schema]` and `[metadata-init]`.

The copies in `metadata/backups/` are never deleted by the server. Once the upgraded server has run fine for a
while, delete the old ones yourself.

### Upgrade procedure

1. Read the [CHANGELOG](../CHANGELOG.md) of every version between yours and the new one, especially the
   **Upgrade note** entries.
2. [Back up](#backing-up) `metadata/` and `data/`. The automatic copy covers only the metadata database.
3. Install the new version: `install.sh` with the new zip ([deployment](deployment.md#upgrade)), or a container from
   the new image with the same volumes.
4. Start it and watch the log for `[metadata-schema]`. If it stops on a failed migration, either fix the cause shown
   in the log (often disk space or permissions) and start again — the migrations that completed are not run twice —
   or go back to the previous version as described below and report the error.

## Downgrades

A server refuses a metadata database with a schema version higher than its own, because it cannot know what the
newer migrations changed. To go back to an older OpenCanard:

1. Stop the server.
2. Restore the metadata database from before the upgrade: either your own backup, or the automatic copy
   `metadata/backups/metadata-schema-v<old>-<time>.duckdb` — rename it to `metadata/metadata.duckdb` (move the
   current file and any `metadata.duckdb.wal` aside first).
3. Install and start the older version.

Changes made after the upgrade (new users, roles, storages, password changes, settings) are lost with the newer
metadata database. The user databases in `data/users/` are kept as they are; a user database created after the
upgrade is no longer registered and stays on disk unused.

## Schema versions

| Version | OpenCanard | Change |
| --- | --- | --- |
| 0 | 0.1.0 | No version table. |
| 1 | 0.2.0 | Tables of 0.1.0 (also completes a 0.1.0 database). |
| 2 | 0.2.0 | `opencanard_users.password_changed_ms` (#45). |

For developers: migrations live in `io.opencanard.schema.MetadataSchema`. Add a new one at the end of the list with
the next number, write its SQL out in full, and never change a migration that was released. Add a line to this table.
