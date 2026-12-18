package io.opencanard.schema;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The schema of the metadata database ({@code metadata.duckdb}) and the numbered migrations that build it (#30).
 * <p>
 * The table {@code opencanard_schema_version} records every migration applied, one row each; the highest
 * {@code version} is the schema version of the database. At startup {@link #upgrade} runs, in order, the migrations
 * newer than that version. Each migration runs in its own transaction together with the row that records it, so a
 * failure leaves the database at the last version that completed.
 * <p>
 * Rules for new migrations:
 * <ul>
 * <li>add a {@link Migration} at the end of {@link #MIGRATIONS} with the next number; never change, renumber or
 * remove one that was released, because installations already recorded it;</li>
 * <li>write the SQL out in the migration, do not reuse a constant of the code that may change later;</li>
 * <li>this list is the only place that creates or changes the metadata tables.</li>
 * </ul>
 * A database created before this table existed (OpenCanard 0.1.0) has version 0. Migration 1 is written so that it
 * also completes such a database, whatever it already has.
 * <p>
 * Before migrating an existing database, a copy of the file is written to the backup directory. A database with a
 * version higher than this server knows was upgraded by a newer OpenCanard: {@link #upgrade} refuses it and changes
 * nothing.
 */
public final class MetadataSchema {

	private static final Logger logger = LogManager.getLogger(MetadataSchema.class);

	public static final String VERSION_TABLE = "opencanard_schema_version";

	static final String CREATE_VERSION_TABLE = "CREATE TABLE IF NOT EXISTS " + VERSION_TABLE + "(" //
			+ "version INTEGER PRIMARY KEY, " //
			+ "description VARCHAR NOT NULL, " //
			+ "applied_at TIMESTAMP NOT NULL DEFAULT now(), " //
			+ "server_version VARCHAR)";

	/** The SQL of one migration; runs inside the migration's transaction. */
	@FunctionalInterface
	public interface Step {
		void apply(Connection conn) throws SQLException;
	}

	/** One numbered change of the schema. */
	public record Migration(int version, String description, Step step) {
	}

	/** Every migration, in order, numbered from 1 without gaps. */
	static final List<Migration> MIGRATIONS = List.of( //
			new Migration(1, "OpenCanard 0.1.0 schema", MetadataSchema::v1Baseline), //
			// Last password change in epoch milliseconds, so it compares with the iat of a JWT without time zone
			// conversions; NULL means never changed. IF NOT EXISTS: development builds before #30 already added it.
			new Migration(2, "opencanard_users.password_changed_ms (#45)", conn -> execute(conn,
					"ALTER TABLE opencanard_users ADD COLUMN IF NOT EXISTS password_changed_ms BIGINT")));

	/** What {@link #upgrade} did. */
	public record Result(int fromVersion, int toVersion, Path backup) {
		public boolean upgraded() {
			return toVersion != fromVersion;
		}
	}

	/** Thrown when the database was upgraded by a newer OpenCanard than this one. Nothing was changed. */
	public static final class NewerSchemaException extends IllegalStateException {
		private static final long serialVersionUID = 1L;
		private final int databaseVersion;

		NewerSchemaException(String message, int databaseVersion) {
			super(message);
			this.databaseVersion = databaseVersion;
		}

		public int databaseVersion() {
			return databaseVersion;
		}
	}

	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private MetadataSchema() {
	}

	/** The schema version this server builds: the number of the last migration. */
	public static int latestVersion() {
		return MIGRATIONS.get(MIGRATIONS.size() - 1).version();
	}

	/**
	 * Brings the metadata database to {@link #latestVersion()}. The file is created when missing. Must run before
	 * anything else opens the file.
	 *
	 * @param dbFile        the metadata database file
	 * @param backupDir     where the copy taken before a migration goes; created when needed
	 * @param serverVersion recorded with each migration applied, for the record only
	 * @throws NewerSchemaException the database has a version this server does not know; it was left untouched
	 * @throws IOException          the backup could not be written; no migration was run
	 * @throws SQLException         a migration failed; the database stays at the last version that completed and the
	 *                              message names the backup
	 */
	public static Result upgrade(Path dbFile, Path backupDir, String serverVersion) throws IOException, SQLException {
		return upgrade(dbFile, backupDir, serverVersion, MIGRATIONS);
	}

	/** {@link #upgrade(Path, Path, String)} with another list of migrations, for tests. */
	static Result upgrade(Path dbFile, Path backupDir, String serverVersion, List<Migration> migrations)
			throws IOException, SQLException {
		String url = jdbcUrl(dbFile);
		int latest = migrations.get(migrations.size() - 1).version();
		int from;
		boolean empty;
		try (Connection conn = DriverManager.getConnection(url)) {
			empty = !hasTables(conn);
			from = empty ? 0 : currentVersion(conn);
			if (from > latest) {
				throw new NewerSchemaException(dbFile + " has schema version " + from + ", but this OpenCanard ("
						+ serverVersion + ") only knows up to version " + latest + ". It was upgraded by a newer "
						+ "OpenCanard: run that version, or restore the copy of the metadata database taken before the "
						+ "upgrade (see docs/operations.md). Nothing was changed.", from);
			}
			if (from == latest) {
				logger.info("[metadata-schema] {} is at schema version {}, nothing to migrate", dbFile, from);
				return new Result(from, from, null);
			}
			if (!empty) {
				// Everything into the main file, so the copy below is the whole database
				execute(conn, "CHECKPOINT");
			}
		}

		Path backup = null;
		if (empty) {
			logger.info("[metadata-schema] {} is new, building schema version {}", dbFile, latest);
		} else {
			backup = backup(dbFile, backupDir, from);
			logger.info("[metadata-schema] {} is at schema version {}, migrating to {}; copy saved as {}", dbFile, from,
					latest, backup);
		}

		int reached = from;
		try (Connection conn = DriverManager.getConnection(url)) {
			for (Migration m : migrations) {
				if (m.version() <= from) {
					continue;
				}
				apply(conn, m, serverVersion);
				reached = m.version();
			}
			execute(conn, "CHECKPOINT");
		} catch (SQLException | RuntimeException e) {
			int failed = reached + 1;
			String where = backup == null ? "" : " The copy taken before the upgrade is " + backup + ".";
			logger.error("[metadata-schema] migration {} failed; {} stays at schema version {}.{}", failed, dbFile,
					reached, where, e);
			throw new SQLException("Migration " + failed + " of the metadata database failed: " + e.getMessage()
					+ ". The database stays at schema version " + reached + "." + where, e);
		}
		return new Result(from, latest, backup);
	}

	/** The highest version recorded, 0 when the database has no version table (OpenCanard 0.1.0). */
	public static int currentVersion(Connection conn) throws SQLException {
		if (!tableExists(conn, VERSION_TABLE)) {
			return 0;
		}
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(version), 0) FROM main." + VERSION_TABLE)) {
			return rs.next() ? rs.getInt(1) : 0;
		}
	}

	private static void apply(Connection conn, Migration m, String serverVersion) throws SQLException {
		long t0 = System.currentTimeMillis();
		boolean autoCommit = conn.getAutoCommit();
		conn.setAutoCommit(false);
		try {
			execute(conn, CREATE_VERSION_TABLE);
			m.step().apply(conn);
			try (PreparedStatement ps = conn.prepareStatement("INSERT INTO main." + VERSION_TABLE
					+ "(version, description, applied_at, server_version) VALUES (?, ?, now(), ?)")) {
				ps.setInt(1, m.version());
				ps.setString(2, m.description());
				ps.setString(3, serverVersion);
				ps.executeUpdate();
			}
			conn.commit();
		} catch (SQLException | RuntimeException e) {
			try {
				conn.rollback();
			} catch (SQLException r) {
				e.addSuppressed(r);
			}
			throw e;
		} finally {
			conn.setAutoCommit(autoCommit);
		}
		logger.info("[metadata-schema] migration {} applied ({}) in {} ms", m.version(), m.description(),
				System.currentTimeMillis() - t0);
	}

	/**
	 * Copies the database to {@code <backupDir>/<name>-schema-v<version>-<yyyyMMdd-HHmmss>.duckdb}, readable by the
	 * owner only (it holds password hashes). Written under a temporary name first, so an interrupted copy never looks
	 * like a backup.
	 */
	static Path backup(Path dbFile, Path backupDir, int version) throws IOException {
		Files.createDirectories(backupDir);
		ownerOnly(backupDir, "rwx------");
		String name = dbFile.getFileName().toString();
		String stem = name.endsWith(".duckdb") ? name.substring(0, name.length() - ".duckdb".length()) : name;
		String base = stem + "-schema-v" + version + "-" + LocalDateTime.now().format(STAMP);
		Path target = backupDir.resolve(base + ".duckdb");
		for (int i = 2; Files.exists(target); i++) {
			target = backupDir.resolve(base + "-" + i + ".duckdb");
		}
		Path part = target.resolveSibling(target.getFileName() + ".part");
		Files.copy(dbFile, part, StandardCopyOption.REPLACE_EXISTING);
		ownerOnly(part, "rw-------");
		Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
		// After CHECKPOINT and close there is normally no WAL; copy it if one is left, the backup needs both
		Path wal = dbFile.resolveSibling(name + ".wal");
		if (Files.exists(wal)) {
			Path walCopy = target.resolveSibling(target.getFileName() + ".wal");
			Files.copy(wal, walCopy, StandardCopyOption.REPLACE_EXISTING);
			ownerOnly(walCopy, "rw-------");
		}
		return target;
	}

	private static void ownerOnly(Path path, String permissions) {
		try {
			Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
		} catch (UnsupportedOperationException | IOException e) {
			// Windows and other file systems without POSIX permissions: the directory's own permissions apply
		}
	}

	// ============================
	// Migrations
	// ============================

	/**
	 * The tables of OpenCanard 0.1.0 and its built-in roles. Every statement is a no-op on what already exists, so it
	 * also completes a database created by 0.1.0 or by earlier development builds, where the roles were a single
	 * {@code role} column of {@code opencanard_users}: that column is moved into {@code opencanard_user_roles} and
	 * dropped.
	 */
	private static void v1Baseline(Connection conn) throws SQLException {
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_users(" //
				+ "username VARCHAR PRIMARY KEY, " //
				+ "password_hash VARCHAR NOT NULL, " //
				+ "created_at TIMESTAMP NOT NULL DEFAULT now())");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_roles(" //
				+ "name VARCHAR PRIMARY KEY, " //
				+ "description VARCHAR NOT NULL DEFAULT '')");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_user_roles(" //
				+ "username VARCHAR NOT NULL, " //
				+ "role_name VARCHAR NOT NULL, " //
				+ "PRIMARY KEY (username, role_name))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_user_privileges(" //
				+ "username VARCHAR NOT NULL, " //
				+ "privilege VARCHAR NOT NULL, " //
				+ "PRIMARY KEY (username, privilege))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_role_privileges(" //
				+ "role_name VARCHAR NOT NULL, " //
				+ "privilege VARCHAR NOT NULL, " //
				+ "PRIMARY KEY (role_name, privilege))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_databases(" //
				+ "login VARCHAR NOT NULL, " //
				+ "database_name VARCHAR NOT NULL, " //
				+ "duckdb_file VARCHAR NOT NULL, " //
				+ "created_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "PRIMARY KEY (login, database_name))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_storages(" //
				+ "login VARCHAR NOT NULL, " //
				+ "name VARCHAR NOT NULL, " //
				+ "bucket VARCHAR NOT NULL, " //
				+ "region VARCHAR NOT NULL, " //
				+ "endpoint VARCHAR, " //
				+ "url_style VARCHAR NOT NULL DEFAULT 'vhost', " //
				+ "use_ssl BOOLEAN NOT NULL DEFAULT true, " //
				+ "path_prefix VARCHAR NOT NULL DEFAULT '', " //
				+ "access_key_id VARCHAR NOT NULL, " //
				+ "secret_access_key_enc VARCHAR NOT NULL, " //
				+ "created_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "updated_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "PRIMARY KEY (login, name))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_settings(" //
				+ "name VARCHAR PRIMARY KEY, " //
				+ "value VARCHAR NOT NULL, " //
				+ "updated_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "updated_by VARCHAR)");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_sources(" //
				+ "login VARCHAR NOT NULL, " //
				+ "name VARCHAR NOT NULL, " //
				+ "type VARCHAR NOT NULL, " //
				+ "host VARCHAR, " //
				+ "port INTEGER, " //
				+ "database_name VARCHAR, " //
				+ "username VARCHAR, " //
				+ "path VARCHAR, " //
				+ "read_only BOOLEAN NOT NULL DEFAULT true, " //
				+ "password_enc VARCHAR NOT NULL DEFAULT '', " //
				+ "created_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "updated_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "PRIMARY KEY (login, name))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_user_extensions(" //
				+ "username VARCHAR NOT NULL, " //
				+ "extension VARCHAR NOT NULL, " //
				+ "enabled_at TIMESTAMP NOT NULL DEFAULT now(), " //
				+ "PRIMARY KEY (username, extension))");
		execute(conn, "CREATE TABLE IF NOT EXISTS opencanard_table_history(" //
				+ "owner VARCHAR NOT NULL, " //
				+ "catalog_name VARCHAR NOT NULL, " //
				+ "schema_name VARCHAR NOT NULL, " //
				+ "table_name VARCHAR NOT NULL, " //
				+ "created_by VARCHAR, " //
				+ "created_at TIMESTAMPTZ, " //
				+ "modified_by VARCHAR NOT NULL, " //
				+ "modified_at TIMESTAMPTZ NOT NULL, " //
				+ "PRIMARY KEY (owner, catalog_name, schema_name, table_name))");

		// Built-in roles
		insertRoleIfMissing(conn, "admin", "Administrators: manage users and roles, work on the metadata database");
		insertRoleIfMissing(conn, "user", "Regular users: work on their own database");

		// Development builds before 0.1.0: one "role" column in opencanard_users
		if (columnExists(conn, "opencanard_users", "role")) {
			try (Statement st = conn.createStatement()) {
				int newRoles = st.executeUpdate("INSERT INTO opencanard_roles(name, description) "
						+ "SELECT DISTINCT u.\"role\", 'Migrated from the role column' FROM opencanard_users u "
						+ "WHERE u.\"role\" IS NOT NULL AND u.\"role\" <> '' "
						+ "AND NOT EXISTS (SELECT 1 FROM opencanard_roles r WHERE r.name = u.\"role\")");
				int assigned = st.executeUpdate("INSERT INTO opencanard_user_roles(username, role_name) "
						+ "SELECT u.username, u.\"role\" FROM opencanard_users u "
						+ "WHERE u.\"role\" IS NOT NULL AND u.\"role\" <> '' AND NOT EXISTS (SELECT 1 FROM "
						+ "opencanard_user_roles x WHERE x.username = u.username AND x.role_name = u.\"role\")");
				st.execute("ALTER TABLE opencanard_users DROP COLUMN \"role\"");
				logger.info("[metadata-schema] {} role(s) added, {} assignment(s) moved, column role dropped",
						newRoles, assigned);
			}
		}
	}

	// ============================
	// Helpers
	// ============================

	private static void insertRoleIfMissing(Connection conn, String name, String description) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("INSERT INTO opencanard_roles(name, description) "
				+ "SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM opencanard_roles WHERE name = ?)")) {
			ps.setString(1, name);
			ps.setString(2, description);
			ps.setString(3, name);
			ps.executeUpdate();
		}
	}

	private static void execute(Connection conn, String sql) throws SQLException {
		try (Statement st = conn.createStatement()) {
			st.execute(sql);
		}
	}

	private static boolean hasTables(Connection conn) throws SQLException {
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.tables "
						+ "WHERE table_catalog = current_database() AND table_schema = 'main'")) {
			return rs.next() && rs.getInt(1) > 0;
		}
	}

	static boolean tableExists(Connection conn, String table) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM information_schema.tables "
				+ "WHERE table_catalog = current_database() AND table_schema = 'main' AND table_name = ?")) {
			ps.setString(1, table);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() && rs.getInt(1) > 0;
			}
		}
	}

	static boolean columnExists(Connection conn, String table, String column) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM information_schema.columns "
				+ "WHERE table_catalog = current_database() AND table_schema = 'main' AND table_name = ? "
				+ "AND column_name = ?")) {
			ps.setString(1, table);
			ps.setString(2, column);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() && rs.getInt(1) > 0;
			}
		}
	}

	static String jdbcUrl(Path dbFile) {
		return "jdbc:duckdb:" + dbFile.toAbsolutePath().toString().replace("\\", "/");
	}
}
