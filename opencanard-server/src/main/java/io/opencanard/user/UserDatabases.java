package io.opencanard.user;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

import io.opencanard.settings.ServerSettings;
import io.opencanard.storage.StorageService;

/**
 * Manages the personal DuckDB files of the users, stored in {@code <dir>} and listed in the table
 * {@code opencanard_databases} of the metadata database (see {@link DatabaseRegistry}).
 * <ul>
 * <li>{@link #create} builds a new, empty database file for a user;</li>
 * <li>{@link #connect} looks the login up in the registry, opens (once per file, lazily) the registered
 * file and hands out a new connection to it for every call, so concurrent requests never share a JDBC
 * connection. The caller closes the connection it gets; that does not close the database;</li>
 * <li>{@link #reconcile} runs at startup and makes sure every non-admin user has a registered database.</li>
 * </ul>
 * A database file is never created by {@link #connect}: DuckDB creates a file just by connecting to a
 * path, so existence is checked first.
 * <p>
 * Every database is locked down by {@link DuckDBSandbox} when it is opened, before any connection to it is handed
 * out: user SQL cannot read or write files outside its own database and its S3 storages (#24).
 * <p>
 * Before the lock, {@link #open} also applies the DuckDB settings of {@link ServerSettings} (memory limit, threads,
 * temporary directory, #27) and loads the extensions the user enabled (privilege {@link Privileges#LOAD_EXTENSIONS},
 * #37): once locked, DuckDB refuses both {@code SET} and {@code LOAD}. Both are part of the {@link Profile}, so a
 * change of either reopens the database on the user's next connection (#38).
 */
public class UserDatabases implements AutoCloseable {

	private static final Logger logger = LogManager.getLogger(UserDatabases.class);

	private final Path dir;
	private final Connection metadatadb;
	private final DatabaseRegistry registry = new DatabaseRegistry();
	/** One open "base" connection per database file; it keeps the database open between requests. */
	private final Map<String, DuckDBConnection> open = new HashMap<>();
	/** How each entry of {@link #open} was opened: access mode and sandbox. */
	private final Map<String, Profile> openProfile = new HashMap<>();
	private final DuckDBSandbox sandbox;
	private volatile ServerSettings settings;
	/**
	 * The extensions loaded in each entry of {@link #open}, read just before the lock: once locked, DuckDB refuses
	 * {@code duckdb_extensions()} (it reads the extension directory). Nothing loads afterwards.
	 */
	private final Map<String, java.util.Set<String>> loadedAtOpen = new HashMap<>();

	/** Extension names DuckDB uses; also keeps them safe in a {@code LOAD} statement. */
	private static final Pattern EXTENSION = Pattern.compile("[a-z][a-z0-9_]{0,63}");

	/**
	 * How a database is opened. DuckDB fixes all of it when it opens the file (the sandbox locks the configuration),
	 * so a connection that needs another profile requires closing and opening the file again.
	 *
	 * @param readOnly           {@code access_mode=READ_ONLY} (privilege {@link Privileges#READ_ONLY})
	 * @param allowedDirectories what the sandbox lets the user reach, see {@link DuckDBSandbox#allowedDirectories}
	 * @param extensions         the extensions loaded before the lock (privilege {@link Privileges#LOAD_EXTENSIONS}),
	 *                           sorted
	 * @param settingsVersion    the {@link ServerSettings#version} whose DuckDB settings were applied
	 * @param sources            the {@link PreLock#fingerprint} of the user's external sources, attached before the lock
	 */
	record Profile(boolean readOnly, List<String> allowedDirectories, List<String> extensions, long settingsVersion,
			String sources) {
	}

	/**
	 * The extensions loaded in the login's database, as read when it was opened (empty when it is not open). The
	 * sandboxed database itself cannot list them.
	 */
	public java.util.Set<String> loadedExtensions(String login) throws SQLException {
		DatabaseRegistry.Entry entry;
		try (Connection meta = ((DuckDBConnection) metadatadb).duplicate()) {
			entry = registry.find(meta, login);
		}
		if (entry == null) {
			return java.util.Set.of();
		}
		String key = dir.resolve(entry.getDuckdbFile()).normalize().toString();
		synchronized (this) {
			return loadedAtOpen.getOrDefault(key, java.util.Set.of());
		}
	}

	/** The sandbox every user database is locked down with. */
	public DuckDBSandbox sandbox() {
		return sandbox;
	}

	/** The resource settings applied to every database before it is locked (none: DuckDB's defaults). */
	public void setSettings(ServerSettings settings) {
		this.settings = settings;
	}

	/**
	 * Called when an admin changes the settings. A locked database cannot take them: every open one is opened again,
	 * with the new values, on its user's next connection (once the queries it is running have finished).
	 *
	 * @param problems receives a note for the admin when databases are open
	 */
	public synchronized void applySettings(List<String> problems) {
		if (!open.isEmpty()) {
			problems.add(open.size() + " open user database(s) take the new values when they are next used, once "
					+ "their running queries finish.");
		}
		logger.info("[user-db] settings changed: {} open database(s) reopen on their next connection", open.size());
	}

	/** The name of a database for its temp subfolder and the logs: the file name without {@code .duckdb}. */
	static String instanceName(Path file) {
		String name = file.getFileName().toString();
		return name.endsWith(".duckdb") ? name.substring(0, name.length() - ".duckdb".length()) : name;
	}

	public UserDatabases(Path dir, Connection metadatadb, DuckDBSandbox sandbox) throws IOException {
		this.metadatadb = metadatadb;
		this.sandbox = sandbox;
		this.dir = dir.toAbsolutePath().normalize();
		Files.createDirectories(this.dir);
		logger.info("[user-db] user databases are stored in {}", this.dir);
	}

	public Path databaseFile(String username) {
		return UsernameValidator.databaseFile(dir, username);
	}

	/** The name stored in {@code opencanard_databases.duckdb_file} for the default database of a user. */
	public static String fileName(String username) {
		return username + ".duckdb";
	}

	public boolean exists(String username) {
		return Files.exists(databaseFile(username));
	}

	/**
	 * Creates an empty database for the user. It is built in a temporary file and moved into place when
	 * complete, so a user's file never exists half-written.
	 *
	 * @throws FileAlreadyExistsException if the user already has a database file
	 */
	public synchronized void create(String username) throws Exception {
		Path file = databaseFile(username);
		if (Files.exists(file)) {
			throw new FileAlreadyExistsException(file.toString());
		}

		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		Path tmpWal = file.resolveSibling(file.getFileName() + ".tmp.wal");
		try {
			Files.deleteIfExists(tmp);
			Files.deleteIfExists(tmpWal);

			try (Connection conn = DriverManager.getConnection(url(tmp)); Statement stmt = conn.createStatement()) {
				stmt.execute("CHECKPOINT");
			}
			logger.info("[user-db] created {} ({} bytes), moving it to {}", tmp.getFileName(), Files.size(tmp), file);

			Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
			logger.info("[user-db] database of '{}' is ready: {}", username, file);
		} catch (Exception e) {
			logger.error("[user-db] failed to create the database of '{}'", username, e);
			Files.deleteIfExists(tmp);
			Files.deleteIfExists(tmpWal);
			throw e;
		}
	}

	/** Closes and removes the user's database file (used to roll back a failed user creation). */
	public synchronized void delete(String username) throws Exception {
		Path file = databaseFile(username);
		DuckDBConnection base = open.remove(file.toString());
		openProfile.remove(file.toString());
		loadedAtOpen.remove(file.toString());
		if (base != null) {
			base.close();
		}
		boolean removed = Files.deleteIfExists(file);
		Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".wal"));
		logger.info("[user-db] database of '{}' removed (file existed: {})", username, removed);
	}

	/**
	 * Closes and removes a database file given by its name inside the user databases directory (as stored in
	 * {@code opencanard_databases.duckdb_file}), together with its {@code .wal}.
	 *
	 * @return true if the file existed
	 * @throws IOException if the name points outside the directory or the file cannot be removed (for example
	 *                     because a query still holds it open on Windows)
	 */
	public synchronized boolean deleteFile(String duckdbFile) throws IOException {
		Path file = dir.resolve(duckdbFile).normalize();
		if (!file.startsWith(dir) || file.equals(dir)) {
			throw new IOException("Refusing to remove '" + duckdbFile + "': it is outside " + dir);
		}
		DuckDBConnection base = open.remove(file.toString());
		openProfile.remove(file.toString());
		loadedAtOpen.remove(file.toString());
		if (base != null) {
			try {
				base.close();
			} catch (SQLException e) {
				logger.warn("[user-db] could not close {} before removing it: {}", file, e.getMessage());
			}
		}
		boolean removed = Files.deleteIfExists(file);
		Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".wal"));
		logger.info("[user-db] removed {} (file existed: {})", file, removed);
		return removed;
	}

	/** {@link #connect(String, boolean, List, List, PreLock)} read-write, without storages, extensions nor sources. */
	public Connection connect(String login) throws SQLException {
		return connect(login, false, List.of(), List.of(), PreLock.NONE);
	}

	/**
	 * A new connection to the database registered for the login in {@code opencanard_databases}, or
	 * {@code null} if the login has none. The caller must close it.
	 * <p>
	 * With {@code readOnly} the file is opened with {@code access_mode=READ_ONLY} (privilege
	 * {@link Privileges#READ_ONLY}). DuckDB fixes the access mode when it opens a file and refuses a second instance of
	 * the same file with another mode, so when the mode asked for differs from the one the file is open with, the
	 * file is closed and opened again. That only succeeds once the connections handed out before (running queries)
	 * are closed; until then the call fails, so a read-only user never gets a writable connection.
	 * <p>
	 * The same holds for the sandbox ({@link DuckDBSandbox}): {@code storageScopes} are the S3 locations of the user's
	 * storages, and when they differ from the ones the file was opened with (a storage was added, changed or removed),
	 * the file is opened again with the new ones. Likewise when the user's {@code extensions} or the server settings
	 * changed: both are applied before the lock.
	 *
	 * @param extensions the extensions to load (privilege {@link Privileges#LOAD_EXTENSIONS}); null or empty: none
	 * @param preLock    the user's external sources, attached before the lock; null: none
	 * @throws SQLException if the registered file is missing or lies outside the user databases directory, the file
	 *                      is still in use with another access mode or sandbox, or the sandbox cannot be put in place
	 */
	public Connection connect(String login, boolean readOnly, List<String> storageScopes, List<String> extensions,
			PreLock preLock) throws SQLException {
		PreLock hook = preLock == null ? PreLock.NONE : preLock;
		if (login == null) {
			return null;
		}
		DatabaseRegistry.Entry entry;
		try (Connection meta = ((DuckDBConnection) metadatadb).duplicate()) {
			entry = registry.find(meta, login);
		}
		if (entry == null) {
			return null;
		}

		Path file = dir.resolve(entry.getDuckdbFile()).normalize();
		if (!file.startsWith(dir)) {
			throw new SQLException("The database registered for '" + login + "' is outside " + dir);
		}

		ServerSettings s = settings;
		Profile profile = new Profile(readOnly, sandbox.allowedDirectories(storageScopes),
				extensions == null ? List.of() : List.copyOf(new TreeSet<>(extensions)), s == null ? 0 : s.version(),
				hook.fingerprint());
		DuckDBConnection base;
		String key = file.toString();
		synchronized (this) {
			base = open.get(key);
			Profile current = openProfile.get(key);
			if (base != null && !profile.equals(current)) {
				logger.info("[user-db] {} changes from {} to {}, reopening it", file, current, profile);
				open.remove(key);
				openProfile.remove(key);
				loadedAtOpen.remove(key);
				try {
					base.close();
				} catch (SQLException e) {
					logger.warn("[user-db] could not close {} before reopening it: {}", file, e.getMessage());
				}
				base = null;
			}
			if (base == null) {
				if (Files.notExists(file)) {
					throw new SQLException("The database '" + entry.getDatabaseName() + "' of '" + login
							+ "' is registered as " + file + " but the file does not exist");
				}
				try {
					base = open(login, file, profile, hook);
				} catch (SQLException e) {
					throw new SQLException("The database '" + entry.getDatabaseName() + "' of '" + login
							+ "' cannot be opened " + (readOnly ? "read-only" : "read-write")
							+ ". If its access mode, sources, extensions or the server settings were just changed, queries "
							+ "started before still hold it: try again when they finish (" + e.getMessage() + ")", e);
				}
				open.put(key, base);
				openProfile.put(key, profile);
			}
		}
		return base.duplicate();
	}

	/**
	 * Startup check of the registry:
	 * <ul>
	 * <li>every non-admin user without a registered database gets one: the existing {@code <login>.duckdb}
	 * is registered, or a new empty file is created and registered. Admins use the metadata database and
	 * get none;</li>
	 * <li>a registered file that does not exist is reported as an error (it is not recreated, its owner
	 * cannot connect until it is restored or the row removed).</li>
	 * </ul>
	 */
	public synchronized void reconcile() {
		logger.info("[user-db] checking opencanard_databases against opencanard_users and {}", dir);
		try (Connection meta = ((DuckDBConnection) metadatadb).duplicate()) {
			java.util.Set<String> registered = new java.util.HashSet<>();
			for (DatabaseRegistry.Entry e : registry.list(meta)) {
				registered.add(e.getLogin());
				Path file = dir.resolve(e.getDuckdbFile()).normalize();
				if (Files.exists(file)) {
					logger.info("[user-db] '{}' -> {} ({}) OK", e.getLogin(), e.getDuckdbFile(), e.getDatabaseName());
				} else {
					logger.error("[user-db] '{}' is registered with {} but {} does not exist", e.getLogin(),
							e.getDuckdbFile(), file);
				}
			}

			java.util.List<String> logins = new java.util.ArrayList<>();
			try (Statement st = meta.createStatement();
					java.sql.ResultSet rs = st.executeQuery(NON_ADMINS)) {
				while (rs.next()) {
					logins.add(rs.getString(1));
				}
			}
			for (String login : logins) {
				if (!registered.contains(login)) {
					ensureDatabase(meta, login);
				}
			}
		} catch (Exception e) {
			logger.error("[user-db] the registry check failed", e);
		}
	}

	/** Users without the role {@code admin} (roles are in {@code opencanard_user_roles}). */
	private static final String NON_ADMINS = "SELECT u.username FROM main.opencanard_users u WHERE NOT EXISTS ("
			+ "SELECT 1 FROM main.opencanard_user_roles r WHERE r.username = u.username AND r.role_name = 'admin') "
			+ "ORDER BY u.username";

	/**
	 * Makes sure the login has a registered database: nothing happens if it has one; otherwise the existing
	 * {@code <login>.duckdb} is registered, or a new empty file is created and registered. Used for a user that stops
	 * being an admin. Failures are logged, not thrown: the user then cannot connect until the next startup check.
	 */
	public synchronized void ensureDatabase(String login) {
		try (Connection meta = ((DuckDBConnection) metadatadb).duplicate()) {
			if (registry.find(meta, login) == null) {
				ensureDatabase(meta, login);
			}
		} catch (Exception e) {
			logger.error("[user-db] could not check the database of '{}'", login, e);
		}
	}

	private void ensureDatabase(Connection meta, String login) {
		if (!UsernameValidator.isValid(login)) {
			logger.error("[user-db] user '{}' has no database and its name is not a valid file name", login);
			return;
		}
		try {
			if (Files.exists(databaseFile(login))) {
				logger.info("[user-db] user '{}' has no registry row, registering the existing file", login);
			} else {
				logger.info("[user-db] user '{}' has no database, creating it", login);
				create(login);
			}
			registry.insert(meta, login, login, fileName(login));
			logger.info("[user-db] registered '{}' -> {}", login, fileName(login));
		} catch (Exception e) {
			logger.error("[user-db] could not set up the database of '{}'", login, e);
		}
	}

	private DuckDBConnection open(String username, Path file, Profile profile, PreLock preLock) throws SQLException {
		boolean readOnly = profile.readOnly();
		DuckDBConnection conn = (DuckDBConnection) DriverManager
				.getConnection(readOnly ? url(file) + ";access_mode=READ_ONLY" : url(file));
		if (readOnly) {
			// never hand out a writable connection to a read-only user: check what DuckDB actually opened
			boolean confirmed;
			try (Statement stmt = conn.createStatement();
					java.sql.ResultSet rs = stmt.executeQuery(
							"SELECT readonly FROM duckdb_databases() WHERE database_name = current_database()")) {
				confirmed = rs.next() && rs.getBoolean(1);
			} catch (SQLException e) {
				conn.close();
				throw e;
			}
			if (!confirmed) {
				conn.close();
				throw new SQLException("DuckDB did not open " + file + " in read-only mode");
			}
		}
		try (Statement stmt = conn.createStatement()) {
			// First of all: DuckDB refuses to change this once anything has touched the secret manager (the S3
			// secrets of Delta sources, the MySQL / PostgreSQL secrets of #39), so the sandbox could not set it later
			stmt.execute("SET allow_persistent_secrets = false");
		} catch (SQLException e) {
			conn.close();
			throw new SQLException("Cannot prepare the database of '" + username + "': " + e.getMessage(), e);
		}
		try (Statement stmt = conn.createStatement()) {
			// Not needed for Arrow streaming (the JDBC driver exports Arrow itself) and not published for DuckDB 2.0:
			// loaded when available, a failure is only logged
			stmt.execute("INSTALL arrow;");
			stmt.execute("LOAD arrow;");
		} catch (SQLException e) {
			logger.warn("[user-db] DuckDB arrow extension not available for '{}' ({}); not needed", username,
					e.getMessage());
		}
		if (DuckDBSandbox.needsHttpfs(profile.allowedDirectories())) {
			// the sandbox forbids LOAD afterwards, so S3 works only if httpfs is loaded now
			try {
				StorageService.loadHttpfs(conn);
			} catch (SQLException e) {
				logger.warn("[user-db] S3 storages of '{}' will not work: {}", username, e.getMessage());
			}
		}
		// settings and extensions before the lock: once locked, DuckDB refuses SET and LOAD
		ServerSettings s = settings;
		if (s != null) {
			try {
				s.applyTo(conn, instanceName(file));
			} catch (SQLException e) {
				// the values were checked when they were saved: report it, but do not lock the user out
				logger.error("[user-db] the server settings could not be applied to {}: {}", file, e.getMessage());
			}
		}
		for (String extension : profile.extensions()) {
			if (!EXTENSION.matcher(extension).matches()) {
				continue;
			}
			try (Statement stmt = conn.createStatement()) {
				stmt.execute("LOAD " + extension);
			} catch (SQLException e) {
				logger.warn("[user-db] cannot load the extension {} for '{}': {}", extension, username, e.getMessage());
			}
		}
		// the user's external sources (#39): ATTACH is refused after the lock as well. A source that fails never keeps
		// the user out of its database
		try {
			preLock.apply(conn);
		} catch (RuntimeException e) {
			logger.error("[user-db] the external sources of '{}' could not be attached: {}", username, e.getMessage(), e);
		}
		java.util.Set<String> loaded = new TreeSet<>();
		try (Statement stmt = conn.createStatement();
				java.sql.ResultSet rs = stmt.executeQuery("SELECT extension_name FROM duckdb_extensions() WHERE loaded")) {
			while (rs.next()) {
				loaded.add(rs.getString(1));
			}
		} catch (SQLException e) {
			logger.warn("[user-db] cannot list the extensions loaded for '{}': {}", username, e.getMessage());
		}
		loadedAtOpen.put(file.toString(), java.util.Collections.unmodifiableSet(loaded));
		try {
			sandbox.apply(conn, profile.allowedDirectories());
		} catch (SQLException e) {
			conn.close();
			throw new SQLException("Cannot lock down the database of '" + username + "' (" + e.getMessage()
					+ "): it is not opened", e);
		}
		logger.info("[user-db] opened the database of '{}' ({}, sandboxed, allowed: {}, extensions: {}): {}", username,
				readOnly ? "READ_ONLY" : "READ_WRITE", profile.allowedDirectories(), profile.extensions(), file);
		return conn;
	}

	@Override
	public synchronized void close() {
		for (Map.Entry<String, DuckDBConnection> entry : open.entrySet()) {
			try {
				entry.getValue().close();
			} catch (SQLException e) {
				logger.error("[user-db] failed to close the database of '{}'", entry.getKey(), e);
			}
		}
		open.clear();
		openProfile.clear();
		loadedAtOpen.clear();
		logger.info("[user-db] all user databases closed");
	}

	private static String url(Path file) {
		return "jdbc:duckdb:" + file.toAbsolutePath().toString().replace("\\", "/");
	}
}
