package io.opencanard.sources;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

import io.opencanard.storage.StorageConfig;
import io.opencanard.storage.StorageSecrets;
import io.opencanard.storage.StorageService;
import io.opencanard.user.DuckDBSandbox;
import io.opencanard.user.PreLock;

/**
 * The external sources of each user (#39): MySQL, PostgreSQL, SQLite and Delta, attached to the user's database
 * under their name ({@code SELECT * FROM sales.public.orders}). S3 storages stay in {@link StorageService}.
 * <p>
 * Sources are attached by {@link #preLock} when the user's database is opened, before {@link DuckDBSandbox} locks it:
 * afterwards DuckDB refuses {@code LOAD} and {@code ATTACH}. Passwords are encrypted with the storage key and never
 * returned. Rules:
 * <ul>
 * <li>names: lower case letters, digits and {@code _}, unique per user among its sources and S3 storages, not a
 * DuckDB catalog name ({@code main}, {@code memory}, {@code system}, {@code temp}) nor the user's login (the name of
 * its own database);</li>
 * <li>SQLite: an existing file inside {@code sandbox.allowed.directories};</li>
 * <li>Delta: a location inside one of the user's S3 storages or {@code sandbox.allowed.directories}; always
 * read-only;</li>
 * <li>MySQL / PostgreSQL: any host;</li>
 * <li>the extension of the type must be installed (by an admin); it is loaded for the source.</li>
 * </ul>
 * <pre>
 * opencanard_sources  login, name, type, host, port, database_name, username, path, read_only, password_enc,
 *                     created_at, updated_at, PRIMARY KEY (login, name)
 * </pre>
 */
public class SourceService {

	private static final Logger logger = LogManager.getLogger(SourceService.class);

	public static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS opencanard_sources(" //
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
			+ "PRIMARY KEY (login, name))";

	private static final String COLUMNS = "login, name, type, host, port, database_name, username, path, read_only, "
			+ "password_enc, created_at, updated_at";

	private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
	private static final Set<String> RESERVED = Set.of("main", "memory", "system", "temp", "temporary");
	/** Host names and addresses: no spaces, quotes or other characters a connection string could misread. */
	private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:\\[\\]-]{1,253}");

	/** Thrown for invalid input; the message is for the user. */
	public static class InvalidSourceException extends Exception {
		private static final long serialVersionUID = 1L;

		public InvalidSourceException(String message) {
			super(message);
		}
	}

	/** No source of that name. */
	public static class SourceNotFoundException extends Exception {
		private static final long serialVersionUID = 1L;

		public SourceNotFoundException(String message) {
			super(message);
		}
	}

	private final Connection metadatadb;
	private final StorageService storages;
	private final DuckDBSandbox sandbox;
	/** login -> source name -> error of the last attach ("" when attached). */
	private final Map<String, Map<String, String>> lastAttach = new ConcurrentHashMap<>();

	public SourceService(Connection metadatadb, StorageService storages, DuckDBSandbox sandbox) throws SQLException {
		this.metadatadb = metadatadb;
		this.storages = storages;
		this.sandbox = sandbox;
		try (Connection c = duplicate(); Statement st = c.createStatement()) {
			st.execute(CREATE_TABLE);
		}
	}

	// ----- reading -----

	public List<Source> list(String login) throws SQLException {
		List<Source> out = new ArrayList<>();
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement(
						"SELECT " + COLUMNS + " FROM main.opencanard_sources WHERE login = ? ORDER BY name")) {
			ps.setString(1, login);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					Source s = row(rs);
					if (s != null) {
						out.add(s);
					}
				}
			}
		}
		return out;
	}

	public Source get(String login, String name) throws SQLException, SourceNotFoundException {
		for (Source s : list(login)) {
			if (s.name().equals(name)) {
				return s;
			}
		}
		throw new SourceNotFoundException("You have no source named '" + name + "'");
	}

	/**
	 * A source as the console shows it: everything but the password, plus {@code hasPassword}, {@code extension}
	 * and {@code status} ({@code attached}, {@code error} with {@code error}, or {@code pending} before the
	 * database was opened with it).
	 */
	public Map<String, Object> describe(Source s) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("name", s.name());
		m.put("type", s.type().name());
		m.put("typeLabel", s.type().label);
		m.put("extension", s.type().extension);
		m.put("host", s.host());
		m.put("port", s.port());
		m.put("database", s.database());
		m.put("username", s.username());
		m.put("path", s.path());
		m.put("readOnly", s.readOnly());
		m.put("hasPassword", s.hasPassword());
		m.put("createdAt", s.createdAt() == null ? null : s.createdAt().toString());
		m.put("updatedAt", s.updatedAt() == null ? null : s.updatedAt().toString());
		String error = lastAttach.getOrDefault(s.login(), Map.of()).get(s.name());
		m.put("status", error == null ? "pending" : error.isEmpty() ? "attached" : "error");
		if (error != null && !error.isEmpty()) {
			m.put("error", error);
		}
		return m;
	}

	// ----- changing -----

	/**
	 * Adds a source. The body has {@code name, type, host, port, database, username, password, path, readOnly}.
	 *
	 * @throws InvalidSourceException a missing or invalid value, or a name already in use
	 */
	public synchronized Source create(String login, Map<String, Object> body) throws SQLException, InvalidSourceException {
		String name = text(body, "name");
		checkName(login, name, null);
		Source s = validate(login, name, body, null);
		String password = text(body, "password");
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement("INSERT INTO main.opencanard_sources(" + COLUMNS
						+ ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now())")) {
			bind(ps, s, password == null || password.isEmpty() ? "" : encrypt(login, name, password));
			ps.executeUpdate();
		}
		logger.info("[sources] '{}' added the {} source {}", login, s.type(), name);
		try {
			return get(login, name);
		} catch (SourceNotFoundException e) {
			throw new SQLException("The source '" + name + "' was not saved", e);
		}
	}

	/**
	 * Changes a source; its name and type stay. An empty or missing {@code password} keeps the stored one;
	 * {@code clearPassword: true} removes it.
	 */
	public synchronized Source update(String login, String name, Map<String, Object> body)
			throws SQLException, InvalidSourceException, SourceNotFoundException {
		Source existing = get(login, name);
		Source s = validate(login, name, body, existing);
		String password = text(body, "password");
		String encrypted = Boolean.TRUE.equals(body.get("clearPassword")) ? ""
				: password == null || password.isEmpty() ? existing.passwordEncrypted() : encrypt(login, name, password);
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement("UPDATE main.opencanard_sources SET host = ?, port = ?, "
						+ "database_name = ?, username = ?, path = ?, read_only = ?, password_enc = ?, updated_at = now() "
						+ "WHERE login = ? AND name = ?")) {
			ps.setString(1, s.host());
			setInt(ps, 2, s.port());
			ps.setString(3, s.database());
			ps.setString(4, s.username());
			ps.setString(5, s.path());
			ps.setBoolean(6, s.readOnly());
			ps.setString(7, encrypted);
			ps.setString(8, login);
			ps.setString(9, name);
			ps.executeUpdate();
		}
		logger.info("[sources] '{}' changed the source {}", login, name);
		return get(login, name);
	}

	public synchronized void delete(String login, String name) throws SQLException, SourceNotFoundException {
		get(login, name);
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement("DELETE FROM main.opencanard_sources WHERE login = ? AND name = ?")) {
			ps.setString(1, login);
			ps.setString(2, name);
			ps.executeUpdate();
		}
		Map<String, String> status = lastAttach.get(login);
		if (status != null) {
			status.remove(name);
		}
		logger.info("[sources] '{}' removed the source {}", login, name);
	}

	/** Removes the sources of a user being deleted, inside the caller's transaction. */
	public static void deleteByLogin(Connection db, String login) throws SQLException {
		try (PreparedStatement ps = db.prepareStatement("DELETE FROM main.opencanard_sources WHERE login = ?")) {
			ps.setString(1, login);
			ps.executeUpdate();
		}
	}

	// ----- attaching -----

	/**
	 * What {@link io.opencanard.user.UserDatabases} runs before locking the user's database: loads the extension of
	 * each source and attaches it. A source that fails is recorded (see {@link #describe}) and skipped. Its
	 * fingerprint changes with any source, so a change reopens the database.
	 */
	public PreLock preLock(String login) throws SQLException {
		List<Source> sources = list(login);
		if (sources.isEmpty()) {
			lastAttach.remove(login);
			return PreLock.NONE;
		}
		String fingerprint = fingerprint(sources);
		return new PreLock() {
			@Override
			public String fingerprint() {
				return fingerprint;
			}

			@Override
			public void apply(Connection conn) {
				attachAll(conn, login, sources);
			}
		};
	}

	private void attachAll(Connection conn, String login, List<Source> sources) {
		Map<String, String> status = new ConcurrentHashMap<>();
		boolean s3Delta = sources.stream().anyMatch(s -> s.type() == SourceType.DELTA && isS3(s.path()));
		if (s3Delta) {
			// Delta tables on S3 read through the secrets of the user's S3 storages
			try {
				storages.apply(conn, login);
			} catch (SQLException e) {
				logger.warn("[sources] S3 storages of '{}' not registered before attaching: {}", login, e.getMessage());
			}
		}
		for (Source s : sources) {
			try {
				attach(conn, s, password(s));
				status.put(s.name(), "");
			} catch (SQLException | RuntimeException e) {
				String message = explain(s, e);
				logger.warn("[sources] '{}' source {} not attached: {}", login, s.name(), message);
				status.put(s.name(), message);
			}
		}
		lastAttach.put(login, status);
		logger.info("[sources] '{}': {} of {} source(s) attached", login,
				status.values().stream().filter(String::isEmpty).count(), sources.size());
	}

	/** Loads the extension, creates the secret (MySQL, PostgreSQL) and attaches the source. */
	static void attach(Connection conn, Source s, String password) throws SQLException {
		for (String sql : statements(s, password)) {
			try (Statement st = conn.createStatement()) {
				st.execute(sql);
			}
		}
	}

	/** The statements {@link #attach} runs, in order. They contain the password: never log them. */
	static List<String> statements(Source s, String password) {
		List<String> sql = new ArrayList<>();
		sql.add("LOAD " + s.type().extension);
		String catalog = identifier(s.name());
		switch (s.type()) {
		case MYSQL:
		case POSTGRES: {
			String secret = identifier("opencanard_source_" + s.name());
			StringBuilder b = new StringBuilder("CREATE OR REPLACE TEMPORARY SECRET ").append(secret).append(" (TYPE ")
					.append(s.type().duckdbType).append(", HOST ").append(literal(s.host())).append(", PORT ")
					.append(s.port() == null ? s.type().defaultPort : s.port());
			if (s.database() != null && !s.database().isEmpty()) {
				b.append(", DATABASE ").append(literal(s.database()));
			}
			if (s.username() != null && !s.username().isEmpty()) {
				b.append(", USER ").append(literal(s.username()));
			}
			if (password != null && !password.isEmpty()) {
				b.append(", PASSWORD ").append(literal(password));
			}
			sql.add(b.append(')').toString());
			sql.add("ATTACH '' AS " + catalog + " (TYPE " + s.type().duckdbType + ", SECRET " + secret
					+ (s.readOnly() ? ", READ_ONLY" : "") + ")");
			break;
		}
		case SQLITE:
			sql.add("ATTACH " + literal(s.path()) + " AS " + catalog + " (TYPE sqlite" + (s.readOnly() ? ", READ_ONLY" : "")
					+ ")");
			break;
		case DELTA:
			sql.add("ATTACH " + literal(s.path()) + " AS " + catalog + " (TYPE delta)");
			break;
		default:
			throw new IllegalStateException(s.type().name());
		}
		return sql;
	}

	/**
	 * Tries a source on a throwaway in-memory database, without saving it. With the name of a saved source and no
	 * password, the saved password is used.
	 *
	 * @return a message for the user
	 */
	public String test(String login, Map<String, Object> body) throws SQLException, InvalidSourceException {
		String name = text(body, "name");
		if (name == null || !NAME.matcher(name).matches()) {
			name = "test_source";
		}
		Source existing = null;
		try {
			existing = get(login, name);
		} catch (SourceNotFoundException e) {
			// a new source
		}
		Source s = validate(login, name, body, existing);
		String password = text(body, "password");
		if ((password == null || password.isEmpty()) && existing != null) {
			password = password(existing);
		}
		try (Connection c = DriverManager.getConnection("jdbc:duckdb:")) {
			if (s.type() == SourceType.DELTA && isS3(s.path())) {
				storages.apply(c, login);
			}
			try {
				attach(c, s, password);
			} catch (SQLException e) {
				throw new InvalidSourceException("Could not connect: " + explain(s, e));
			}
			int tables = 0;
			try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM duckdb_tables() WHERE database_name = ?")) {
				ps.setString(1, s.name());
				try (ResultSet rs = ps.executeQuery()) {
					tables = rs.next() ? rs.getInt(1) : 0;
				}
			} catch (SQLException e) {
				// listing is a bonus
			}
			return "Connected to the " + s.type().label + " source"
					+ (s.type() == SourceType.DELTA ? "." : ": " + tables + " table(s) found.");
		}
	}

	// ----- validation -----

	private void checkName(String login, String name, Source existing) throws SQLException, InvalidSourceException {
		if (name == null || !NAME.matcher(name).matches()) {
			throw new InvalidSourceException("The name must start with a lower-case letter and contain only lower-case "
					+ "letters, digits and _ (it becomes the catalog name in SQL)");
		}
		if (RESERVED.contains(name) || name.equals(login)) {
			throw new InvalidSourceException("'" + name + "' is already the name of a DuckDB catalog: pick another one");
		}
		for (Source s : list(login)) {
			if (s.name().equals(name) && existing == null) {
				throw new InvalidSourceException("You already have a source named '" + name + "'");
			}
		}
		for (StorageConfig st : storages.list(login)) {
			if (st.getName().equals(name)) {
				throw new InvalidSourceException("You already have an S3 storage named '" + name + "'");
			}
		}
	}

	/** The source the body describes; on update the type comes from the existing one. */
	private Source validate(String login, String name, Map<String, Object> body, Source existing)
			throws SQLException, InvalidSourceException {
		SourceType type = existing != null ? existing.type() : SourceType.parse(text(body, "type"));
		if (type == null) {
			throw new InvalidSourceException("Choose a type: MYSQL, POSTGRES, SQLITE or DELTA");
		}
		Object ro = body.get("readOnly");
		boolean readOnly = type == SourceType.DELTA || !(ro instanceof Boolean) || (Boolean) ro;
		switch (type) {
		case MYSQL:
		case POSTGRES: {
			String host = text(body, "host");
			if (host == null || !HOST.matcher(host).matches()) {
				throw new InvalidSourceException("Type the host name or IP address of the server");
			}
			Integer port = integer(body, "port");
			if (port == null) {
				port = type.defaultPort;
			}
			if (port < 1 || port > 65535) {
				throw new InvalidSourceException("The port must be between 1 and 65535");
			}
			String database = text(body, "database");
			if (type == SourceType.POSTGRES && (database == null || database.isEmpty())) {
				throw new InvalidSourceException("Type the name of the PostgreSQL database");
			}
			String user = text(body, "username");
			if (user == null || user.isEmpty()) {
				throw new InvalidSourceException("Type the user name to connect with");
			}
			return new Source(login, name, type, host, port, database, user, null, readOnly, null, null, null);
		}
		case SQLITE:
			return new Source(login, name, type, null, null, null, null, sqlitePath(text(body, "path")), readOnly, null,
					null, null);
		case DELTA:
			return new Source(login, name, type, null, null, null, null, deltaPath(login, text(body, "path")), true, null,
					null, null);
		default:
			throw new IllegalStateException(type.name());
		}
	}

	/** An existing file inside one of the local directories of {@code sandbox.allowed.directories}. */
	private String sqlitePath(String path) throws InvalidSourceException {
		List<String> dirs = localAllowedDirectories();
		if (dirs.isEmpty()) {
			throw new InvalidSourceException("SQLite files must be inside the folders an admin allows "
					+ "(sandbox.allowed.directories), and none is set");
		}
		if (path == null || path.isEmpty()) {
			throw new InvalidSourceException("Type the full path of the SQLite file, inside " + String.join(" or ", dirs));
		}
		Path file;
		try {
			file = Paths.get(path).toAbsolutePath().normalize();
		} catch (InvalidPathException e) {
			throw new InvalidSourceException("Not a valid path: " + path);
		}
		String normalized = file.toString().replace('\\', '/');
		if (!startsWithAny(normalized, dirs)) {
			throw new InvalidSourceException("The SQLite file must be inside " + String.join(" or ", dirs));
		}
		if (!Files.isRegularFile(file)) {
			throw new InvalidSourceException("There is no file " + normalized);
		}
		try {
			// a link inside an allowed folder must not lead outside it
			String real = file.toRealPath().toString().replace('\\', '/');
			if (!startsWithAny(real, dirs)) {
				throw new InvalidSourceException("The SQLite file must be inside " + String.join(" or ", dirs));
			}
		} catch (java.io.IOException e) {
			throw new InvalidSourceException("The file " + normalized + " cannot be read");
		}
		return normalized;
	}

	/** Inside one of the user's S3 storages or of {@code sandbox.allowed.directories}. */
	private String deltaPath(String login, String path) throws SQLException, InvalidSourceException {
		if (path == null || path.isEmpty() || path.contains("'") || path.contains("..")) {
			throw new InvalidSourceException("Type the location of the Delta table, for example s3://bucket/folder/table");
		}
		String p = path.trim();
		List<String> allowed = new ArrayList<>();
		for (StorageConfig s : storages.list(login)) {
			String scope = StorageSecrets.scope(s);
			allowed.add(scope.endsWith("/") ? scope : scope + "/");
		}
		allowed.addAll(sandbox.configuredDirectories());
		String withSlash = p.endsWith("/") ? p : p + "/";
		if (!startsWithAny(withSlash, allowed)) {
			throw new InvalidSourceException("The Delta table must be inside one of your S3 storages"
					+ (sandbox.configuredDirectories().isEmpty() ? "" : " or an allowed folder") + ": "
					+ (allowed.isEmpty() ? "add an S3 storage first" : String.join(", ", allowed)));
		}
		return p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
	}

	private List<String> localAllowedDirectories() {
		List<String> out = new ArrayList<>();
		for (String d : sandbox.configuredDirectories()) {
			if (!d.contains("://")) {
				out.add(d);
			}
		}
		return out;
	}

	private static boolean startsWithAny(String value, List<String> prefixes) {
		for (String p : prefixes) {
			if (value.startsWith(p)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isS3(String path) {
		return path != null && (path.startsWith("s3://") || path.startsWith("s3a://") || path.startsWith("s3n://"));
	}

	/** A message for the user; points to the admin when the extension is missing. */
	private static String explain(Source s, Exception e) {
		String m = e.getMessage() == null ? e.toString() : e.getMessage();
		String lower = m.toLowerCase(Locale.ROOT);
		if (lower.contains("not found") && lower.contains("extension") || lower.contains("is not installed")
				|| lower.contains("failed to load") && lower.contains(s.type().extension)) {
			return "The extension " + s.type().extension + " is not installed on the server: ask an admin to install it "
					+ "(Administration › Extensions)";
		}
		return m;
	}

	// ----- secrets -----

	private String password(Source s) {
		if (!s.hasPassword()) {
			return "";
		}
		return storages.secretBox().decrypt(s.passwordEncrypted(), context(s.login(), s.name()));
	}

	private String encrypt(String login, String name, String password) {
		return storages.secretBox().encrypt(password, context(login, name));
	}

	private static String context(String login, String name) {
		return "source:" + login + ":" + name;
	}

	/** Changes with any field of any source; reveals nothing (a hash). */
	private static String fingerprint(List<Source> sources) {
		StringBuilder b = new StringBuilder();
		for (Source s : sources) {
			b.append(s.name()).append('|').append(s.type()).append('|').append(s.host()).append('|').append(s.port())
					.append('|').append(s.database()).append('|').append(s.username()).append('|').append(s.path())
					.append('|').append(s.readOnly()).append('|').append(s.passwordEncrypted()).append('|')
					.append(s.updatedAt()).append('\n');
		}
		try {
			byte[] h = MessageDigest.getInstance("SHA-256").digest(b.toString().getBytes(StandardCharsets.UTF_8));
			return sources.size() + ":" + HexFormat.of().formatHex(h, 0, 8);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	// ----- helpers -----

	private static Source row(ResultSet rs) throws SQLException {
		SourceType type = SourceType.parse(rs.getString("type"));
		if (type == null) {
			return null;
		}
		int port = rs.getInt("port");
		return new Source(rs.getString("login"), rs.getString("name"), type, rs.getString("host"),
				rs.wasNull() ? null : port, rs.getString("database_name"), rs.getString("username"), rs.getString("path"),
				rs.getBoolean("read_only"), rs.getString("password_enc"), rs.getTimestamp("created_at"),
				rs.getTimestamp("updated_at"));
	}

	private static void bind(PreparedStatement ps, Source s, String encrypted) throws SQLException {
		ps.setString(1, s.login());
		ps.setString(2, s.name());
		ps.setString(3, s.type().name());
		ps.setString(4, s.host());
		setInt(ps, 5, s.port());
		ps.setString(6, s.database());
		ps.setString(7, s.username());
		ps.setString(8, s.path());
		ps.setBoolean(9, s.readOnly());
		ps.setString(10, encrypted);
	}

	private static void setInt(PreparedStatement ps, int index, Integer value) throws SQLException {
		if (value == null) {
			ps.setNull(index, Types.INTEGER);
		} else {
			ps.setInt(index, value);
		}
	}

	private static String text(Map<String, Object> body, String key) {
		Object v = body == null ? null : body.get(key);
		return v == null ? null : v.toString().trim();
	}

	private static Integer integer(Map<String, Object> body, String key) throws InvalidSourceException {
		Object v = body == null ? null : body.get(key);
		if (v == null || v.toString().isBlank()) {
			return null;
		}
		if (v instanceof Number) {
			return ((Number) v).intValue();
		}
		try {
			return Integer.parseInt(v.toString().trim());
		} catch (NumberFormatException e) {
			throw new InvalidSourceException("'" + key + "' must be a number");
		}
	}

	private static String identifier(String name) {
		return "\"" + name.replace("\"", "\"\"") + "\"";
	}

	private static String literal(String value) {
		return "'" + (value == null ? "" : value.replace("'", "''")) + "'";
	}

	private Connection duplicate() throws SQLException {
		return ((DuckDBConnection) metadatadb).duplicate();
	}
}
