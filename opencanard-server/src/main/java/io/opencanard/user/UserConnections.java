package io.opencanard.user;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

import io.opencanard.console.TableHistory;
import io.opencanard.query.StatementNotAllowedException;
import io.opencanard.sources.SourceService;
import io.opencanard.storage.StorageConfig;
import io.opencanard.storage.StorageSecrets;
import io.opencanard.storage.StorageService;

/**
 * Decides which database a login works on, for every entry point that runs SQL on behalf of a user
 * (Arrow Flight and the web console):
 * <ul>
 * <li>every user, admins included, gets the DuckDB file registered for the login in {@code opencanard_databases}
 * (#13). An admin without one (the first admin) gets one created on its first query;</li>
 * <li>with {@code admin.database=metadata} (the behaviour before 0.2), users with the role {@code admin} get the
 * <b>metadata</b> database instead, unsandboxed: they can read {@code opencanard_users} and the server's files;</li>
 * <li>a non-admin login without a registered database is refused with {@link NoDatabaseException}: there is no
 * shared fallback.</li>
 * </ul>
 * A user with the privilege {@link Privileges#READ_ONLY} (granted to the user or to one of its roles) gets its
 * database opened with {@code access_mode=READ_ONLY}, and may only run the statements of {@link ReadOnlyStatements}
 * ({@link #checkStatement}). The privilege is read again on every call, so a grant or a revoke applies from the next
 * connection on. It is ignored for admins on the metadata database, which the server keeps open read-write.
 * Before a connection is returned, the S3 storages of the login are registered in it (see
 * {@link StorageService#apply}), so queries on {@code s3://bucket/...} use the user's own credentials.
 * The database of a non-admin user is sandboxed ({@link DuckDBSandbox}): its queries reach only that database, the
 * S3 locations of the user's storages and the directories of {@code sandbox.allowed.directories}.
 * Each call returns a new connection (a duplicate of the open database), which the caller closes. Closing it
 * never closes the underlying database.
 */
public class UserConnections {

	private static final Logger logger = LogManager.getLogger(UserConnections.class);

	/** The login has no database registered in {@code opencanard_databases}. */
	public static class NoDatabaseException extends SQLException {
		private static final long serialVersionUID = 1L;

		public NoDatabaseException(String message) {
			super(message);
		}
	}

	private final Connection metadatadb;
	private final UserDatabases userDatabases;
	private final StorageService storages;
	private final UserRepository userRepository = new UserRepository();
	private final PrivilegeRepository privileges = new PrivilegeRepository();
	private final UserExtensions extensions;
	private final SourceService sources;
	private final TableHistory tableHistory;
	/** {@code admin.database=metadata}: admins query the metadata database, as before 0.2 (#13). */
	private final boolean adminsOnMetadata;

	public UserConnections(Connection metadatadb, UserDatabases userDatabases, StorageService storages)
			throws SQLException {
		this(metadatadb, userDatabases, storages, false);
	}

	/**
	 * @param adminsOnMetadata true to send the queries of admins to the metadata database, unsandboxed (property
	 *                         {@code admin.database=metadata}); false to give them their own sandboxed database
	 */
	public UserConnections(Connection metadatadb, UserDatabases userDatabases, StorageService storages,
			boolean adminsOnMetadata) throws SQLException {
		this.adminsOnMetadata = adminsOnMetadata;
		this.metadatadb = metadatadb;
		this.userDatabases = userDatabases;
		this.storages = storages;
		this.extensions = new UserExtensions(metadatadb, userDatabases);
		this.sources = new SourceService(metadatadb, storages, userDatabases.sandbox());
		this.tableHistory = new TableHistory(() -> ((DuckDBConnection) metadatadb).duplicate());
	}

	/** Who created and last changed each table, as recorded by OpenCanard (#43). */
	public TableHistory tableHistory() {
		return tableHistory;
	}

	/** The key of the database a login works on in {@link TableHistory}: the admins share the metadata database. */
	public String historyOwner(String login) {
		return TableHistory.ownerOf(login, worksOnMetadata(login));
	}

	/** True when admins query the metadata database ({@code admin.database=metadata}). */
	public boolean adminsOnMetadata() {
		return adminsOnMetadata;
	}

	/** True when the queries of the login run on the metadata database: an admin with {@code admin.database=metadata}. */
	public boolean worksOnMetadata(String login) {
		return adminsOnMetadata && isAdmin(login);
	}

	/**
	 * Refuses a statement the login may not run, before it starts (installed as the statement guard of
	 * {@link io.opencanard.query.RunningQueries}): a user with {@link Privileges#READ_ONLY} may only run the statements
	 * of {@link ReadOnlyStatements}, so it cannot write files with {@code COPY ... TO} or {@code EXPORT DATABASE} (#13).
	 *
	 * @throws StatementNotAllowedException when the statement is refused, or the privileges cannot be read
	 */
	public void checkStatement(String login, String sql) {
		boolean readOnly;
		try {
			readOnly = !worksOnMetadata(login) && isReadOnly(login);
		} catch (SQLException e) {
			logger.error("Cannot read the privileges of '{}': its query is refused", login, e);
			throw new StatementNotAllowedException("Your privileges could not be read, try again: " + e.getMessage());
		}
		if (!readOnly) {
			return;
		}
		String refused = ReadOnlyStatements.firstRefused(sql);
		if (refused != null) {
			logger.info("[read-only] '{}' may not run: {}", login, abbreviate(refused));
			throw new StatementNotAllowedException("Your account is read-only (READ_ONLY): it may only query data "
					+ "(SELECT, WITH, DESCRIBE, SHOW, EXPLAIN, ...). This statement is not allowed: " + abbreviate(refused));
		}
	}

	private static String abbreviate(String sql) {
		String oneLine = sql.replaceAll("\\s+", " ").trim();
		return oneLine.length() <= 120 ? oneLine : oneLine.substring(0, 120) + "...";
	}

	/**
	 * Records the tables and views that {@code sql} (one statement or a script) created, changed, renamed or dropped,
	 * after it ran successfully on {@code conn}, a connection of {@code login}. Queries cost nothing; a failure to
	 * record is only logged.
	 */
	public void recordTableChanges(Connection conn, String login, String sql) {
		try {
			if (login == null || !TableHistory.touchesTables(sql)) {
				return;
			}
			tableHistory.record(conn, historyOwner(login), login, sql);
		} catch (RuntimeException e) {
			logger.warn("Cannot record the table changes of '{}': {}", login, e.getMessage());
		}
	}

	/** The extensions users with {@link Privileges#LOAD_EXTENSIONS} chose to load. */
	public UserExtensions extensions() {
		return extensions;
	}

	/** The external sources (MySQL, PostgreSQL, SQLite, Delta) of the users (#39). */
	public SourceService sources() {
		return sources;
	}

	/**
	 * True when the login may add, change and remove its external sources and S3 storages (#39): admins always;
	 * other users need {@link Privileges#LOAD_EXTENSIONS} and not {@link Privileges#READ_ONLY}. Others keep using the
	 * sources they have.
	 */
	public boolean canManageSources(String login) throws SQLException {
		if (isAdmin(login)) {
			return true;
		}
		return !isReadOnly(login) && extensions.allowed(login);
	}

	/** A new connection to the database of the login. The caller must close it. */
	public Connection open(String login) throws SQLException {
		Connection conn = openWithoutStorages(login);
		try {
			storages.apply(conn, login);
		} catch (Exception e) {
			// the connection is still good for everything that does not touch S3
			logger.warn("Cannot register the S3 storages of '{}': {}", login, e.getMessage());
		}
		return conn;
	}

	/**
	 * Registers the S3 storages of the login in its database now, so they work from the next query on, and reports
	 * why when that is not possible (for example, the DuckDB httpfs extension cannot be installed).
	 */
	public void registerStorages(String login) throws SQLException {
		try (Connection conn = openWithoutStorages(login)) {
			storages.apply(conn, login);
		}
	}

	private Connection openWithoutStorages(String login) throws SQLException {
		if (worksOnMetadata(login)) {
			logger.debug("'{}' is an admin and uses the metadata database (admin.database=metadata)", login);
			return ((DuckDBConnection) metadatadb).duplicate();
		}
		boolean readOnly = isReadOnly(login);
		Connection personal = connectPersonal(login, readOnly);
		if (personal == null && isAdmin(login)) {
			// admins work on their own sandboxed database (#13); the first admin has none until now
			logger.info("[user-db] '{}' is an admin without a database of its own: creating it", login);
			userDatabases.ensureDatabase(login);
			personal = connectPersonal(login, readOnly);
		}
		if (personal == null) {
			throw new NoDatabaseException("No database is registered for '" + login + "' in opencanard_databases");
		}
		logger.debug("'{}' uses its registered database{}", login, readOnly ? " (read-only)" : "");
		return personal;
	}

	private Connection connectPersonal(String login, boolean readOnly) throws SQLException {
		// the extensions the user enabled (privilege LOAD_EXTENSIONS) are loaded when the database is opened, before
		// the sandbox locks it
		// the external sources (#39) are attached before the lock as well
		return userDatabases.connect(login, readOnly, storageScopes(login), extensions.toLoad(login),
				sources.preLock(login));
	}

	/**
	 * The S3 locations of the login's storages, which its sandbox lets it reach. When they cannot be read, none: the
	 * user's S3 queries fail, everything else works.
	 */
	private List<String> storageScopes(String login) {
		List<String> scopes = new ArrayList<>();
		try {
			for (StorageConfig s : storages.list(login)) {
				scopes.add(StorageSecrets.scope(s));
			}
		} catch (Exception e) {
			logger.warn("Cannot read the S3 storages of '{}', its queries cannot reach S3: {}", login, e.getMessage());
			return List.of();
		}
		return scopes;
	}

	/**
	 * True when the login has the privilege {@link Privileges#READ_ONLY}, directly or through a role. If the
	 * privileges cannot be read the connection is refused rather than opened writable.
	 */
	public boolean isReadOnly(String login) throws SQLException {
		if (login == null) {
			return false;
		}
		try (Connection c = ((DuckDBConnection) metadatadb).duplicate()) {
			return privileges.has(c, login, Privileges.READ_ONLY);
		}
	}

	/** True when the login has the role {@code admin} in the metadata database. */
	public boolean isAdmin(String login) {
		if (login == null) {
			return false;
		}
		try (Connection c = ((DuckDBConnection) metadatadb).duplicate()) {
			User user = userRepository.getUser(c, login);
			return user != null && user.getRoles() != null && user.getRoles().contains("admin");
		} catch (Exception e) {
			logger.error("Cannot read the role of '{}', treating it as a non-admin", login, e);
			return false;
		}
	}
}
