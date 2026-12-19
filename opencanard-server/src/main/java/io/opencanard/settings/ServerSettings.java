package io.opencanard.settings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

/**
 * Server-wide resource settings that an admin changes from the web console (Administration &gt; DuckDB settings) or
 * with {@code PUT /management/settings}, and that apply to every user (#27).
 * <p>
 * Two groups:
 * <ul>
 * <li><b>DuckDB</b> ({@code memory_limit}, {@code threads}, {@code temp_directory}, {@code max_temp_directory_size}):
 * DuckDB settings of a database instance. Every user has its own database file, opened as its own DuckDB instance, so
 * each limit applies to each user separately (admins share the metadata database). {@link #applyTo} runs them when a
 * database is opened and again on every open database when they change;</li>
 * <li><b>Queries</b> ({@code query_timeout_seconds}, {@code max_queries_per_user}, {@code max_queries_total},
 * {@code max_result_rows}, {@code max_result_mb}): enforced by {@link io.opencanard.query.RunningQueries} for the web
 * console, Arrow Flight and Arrow Flight SQL (the result limits for Arrow Flight and Flight SQL only);</li>
 * <li><b>TPC-H</b> ({@code tpch_max_scale_factor}): the largest scale factor of Options › TPCH Generator (#49), read
 * by {@link io.opencanard.rest.TpchController}.</li>
 * </ul>
 * Where a value comes from, first match wins: the table {@code opencanard_settings} of the metadata database (set from
 * the console), the property {@code <definition.property>} of {@code opencanard.properties}, otherwise the built-in
 * default (DuckDB's own default, or no limit).
 */
public class ServerSettings {

	private static final Logger logger = LogManager.getLogger(ServerSettings.class);

	public static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS opencanard_settings(" //
			+ "name VARCHAR PRIMARY KEY, " //
			+ "value VARCHAR NOT NULL, " //
			+ "updated_at TIMESTAMP NOT NULL DEFAULT now(), " //
			+ "updated_by VARCHAR)";

	public enum Kind {
		/** A DuckDB memory or disk size such as {@code 4GB}, {@code 512MiB} or {@code 80%}. */
		SIZE,
		/** A whole number between {@link Definition#min} and {@link Definition#max}. */
		INTEGER,
		/** A directory; a relative path is resolved against the data directory. */
		PATH
	}

	/**
	 * One setting.
	 *
	 * @param duckdb       true for a DuckDB setting of the same name, run with {@code SET} on every database
	 * @param property     the key in {@code opencanard.properties} that gives its value when the console has not set one
	 * @param defaultLabel what applies when nothing is set, shown in the console
	 */
	public record Definition(String name, String group, String label, String description, Kind kind, boolean duckdb,
			String property, long min, long max, String defaultLabel) {
	}

	public static final String MEMORY_LIMIT = "memory_limit";
	public static final String THREADS = "threads";
	public static final String TEMP_DIRECTORY = "temp_directory";
	public static final String MAX_TEMP_DIRECTORY_SIZE = "max_temp_directory_size";
	public static final String QUERY_TIMEOUT_SECONDS = "query_timeout_seconds";
	public static final String MAX_QUERIES_PER_USER = "max_queries_per_user";
	public static final String MAX_QUERIES_TOTAL = "max_queries_total";
	public static final String MAX_RESULT_ROWS = "max_result_rows";
	public static final String MAX_RESULT_MB = "max_result_mb";
	public static final String TPCH_MAX_SCALE_FACTOR = "tpch_max_scale_factor";
	/** The largest TPC-H scale factor when {@link #TPCH_MAX_SCALE_FACTOR} is not set (sf 10 is about 2.5 GB). */
	public static final long DEFAULT_TPCH_MAX_SCALE_FACTOR = 10;

	public static final List<Definition> ALL = List.of(
			new Definition(MEMORY_LIMIT, "DuckDB", "Memory limit",
					"Most memory one database may use, for example 4GB or 50%. Each user's database has its own limit; "
							+ "admins share the metadata database's. Queries that need more spill to the temporary "
							+ "directory or fail.",
					Kind.SIZE, true, "duckdb.memory_limit", 0, 0, "80% of the RAM"),
			new Definition(THREADS, "DuckDB", "Threads",
					"Most CPU threads one database may use for its queries.",
					Kind.INTEGER, true, "duckdb.threads", 1, 1024,
					"all cores (" + Runtime.getRuntime().availableProcessors() + ")"),
			new Definition(TEMP_DIRECTORY, "DuckDB", "Temporary directory",
					"Where queries spill data that does not fit in memory. Every database gets its own subfolder, "
							+ "named after its file. A relative path is inside the data folder.",
					Kind.PATH, true, "duckdb.temp_directory", 0, 0, "next to each database file (<file>.tmp)"),
			new Definition(MAX_TEMP_DIRECTORY_SIZE, "DuckDB", "Max. temporary directory size",
					"Most disk one database may use for spilled data, for example 20GB.",
					Kind.SIZE, true, "duckdb.max_temp_directory_size", 0, 0, "90% of the free disk space"),
			new Definition(QUERY_TIMEOUT_SECONDS, "Queries", "Query timeout (seconds)",
					"A query that runs longer is cancelled, from the console, Arrow Flight and Flight SQL alike. "
							+ "0 means no limit.",
					Kind.INTEGER, false, "query.timeout.seconds", 0, 7L * 24 * 3600, "no limit"),
			new Definition(MAX_QUERIES_PER_USER, "Queries", "Max. running queries per user",
					"A user who already has this many queries running gets an error for the next one. 0 means no limit.",
					Kind.INTEGER, false, "query.max.per.user", 0, 100_000, "no limit"),
			new Definition(MAX_QUERIES_TOTAL, "Queries", "Max. running queries in total",
					"Queries of all users together. 0 means no limit.",
					Kind.INTEGER, false, "query.max.total", 0, 1_000_000, "no limit"),
			new Definition(MAX_RESULT_ROWS, "Queries", "Max. rows per result",
					"An Arrow Flight or Flight SQL result with more rows is stopped with an error once this many rows "
							+ "have been sent. The web console has its own row limit. 0 means no limit.",
					Kind.INTEGER, false, "query.max.result.rows", 0, Long.MAX_VALUE / 2, "no limit"),
			new Definition(MAX_RESULT_MB, "Queries", "Max. result size (MB)",
					"An Arrow Flight or Flight SQL result is stopped with an error once this many megabytes of Arrow "
							+ "data have been sent. 0 means no limit.",
					Kind.INTEGER, false, "query.max.result.mb", 0, 16L * 1024 * 1024, "no limit"),
			new Definition(TPCH_MAX_SCALE_FACTOR, "TPC-H", "Max. scale factor",
					"Largest scale factor users may pick in Options › TPCH Generator (#49). Scale factor 1 is about "
							+ "250 MB on disk, 10 about 2.5 GB. 0 turns the generator off for everyone.",
					Kind.INTEGER, false, "tpch.max.scale.factor", 0, 100_000,
					Long.toString(DEFAULT_TPCH_MAX_SCALE_FACTOR)));

	/** Sizes DuckDB accepts: a number, an optional unit or a percentage. Nothing that could close the quote. */
	private static final Pattern SIZE = Pattern.compile("-?[0-9]+(\\.[0-9]+)?\\s*([A-Za-z]{1,5}|%)?");

	/** Characters allowed in a temp-directory subfolder name. */
	private static final Pattern UNSAFE_NAME = Pattern.compile("[^A-Za-z0-9_.-]");

	/** The values for the query limits, read by {@link io.opencanard.query.RunningQueries}. */
	public record QueryLimits(long timeoutSeconds, long maxPerUser, long maxTotal, long maxResultRows,
			long maxResultBytes) {
		public static final QueryLimits NONE = new QueryLimits(0, 0, 0, 0, 0);

		public QueryLimits(long timeoutSeconds, long maxPerUser, long maxTotal) {
			this(timeoutSeconds, maxPerUser, maxTotal, 0, 0);
		}
	}

	/** One row of {@code opencanard_settings}. */
	private record Stored(String value, Timestamp updatedAt, String updatedBy) {
	}

	private final Connection metadatadb;
	private final Function<String, String> properties;
	private final Path dataDir;
	private volatile Map<String, Stored> stored = Map.of();
	/** Valid values of {@code opencanard.properties}, checked once at startup; an invalid one is left out. */
	private final Map<String, String> fromProperties = new HashMap<>();
	private final List<Consumer<List<String>>> listeners = new CopyOnWriteArrayList<>();
	/** Goes up on every change, so a database opened with older settings can tell (see {@link #version}). */
	private final AtomicLong version = new AtomicLong();

	/**
	 * @param metadatadb the metadata database; the table {@code opencanard_settings} is created in it if missing
	 * @param properties reads {@code opencanard.properties} (null when the key is not set)
	 * @param dataDir    the data directory, against which a relative temp directory is resolved
	 */
	public ServerSettings(Connection metadatadb, Function<String, String> properties, Path dataDir)
			throws SQLException {
		this.metadatadb = metadatadb;
		this.properties = properties;
		this.dataDir = dataDir.toAbsolutePath().normalize();
		try (Connection c = duplicate(); Statement st = c.createStatement()) {
			st.execute(CREATE_TABLE);
		}
		reload();
		for (Definition d : ALL) {
			String p = property(d);
			if (p != null) {
				try {
					fromProperties.put(d.name(), normalize(d, p));
				} catch (IllegalArgumentException e) {
					logger.error("[settings] {} in opencanard.properties is ignored: {}", d.property(), e.getMessage());
				}
			}
		}
		logger.info("[settings] {}", summary());
	}

	/** Reads the table again. */
	public synchronized void reload() throws SQLException {
		Map<String, Stored> m = new HashMap<>();
		try (Connection c = duplicate();
				Statement st = c.createStatement();
				ResultSet rs = st.executeQuery("SELECT name, value, updated_at, updated_by FROM main.opencanard_settings")) {
			while (rs.next()) {
				m.put(rs.getString(1), new Stored(rs.getString(2), rs.getTimestamp(3), rs.getString(4)));
			}
		}
		stored = Collections.unmodifiableMap(m);
	}

	/**
	 * Called after every change, with a list to which it may add problems to report to the admin (for example a
	 * database the new values could not be applied to).
	 */
	public void addListener(Consumer<List<String>> listener) {
		listeners.add(listener);
	}

	/**
	 * Changes on every {@link #update}. A sandboxed database cannot take new settings once it is locked
	 * ({@code lock_configuration}), so {@link io.opencanard.user.UserDatabases} opens it again when the version it was
	 * opened with is older.
	 */
	public long version() {
		return version.get();
	}

	public static Definition definition(String name) {
		for (Definition d : ALL) {
			if (d.name().equals(name)) {
				return d;
			}
		}
		return null;
	}

	/** The value in force, or "" when nothing is set (the built-in default applies). */
	public String effective(String name) {
		Definition d = definition(name);
		if (d == null) {
			throw new IllegalArgumentException("Unknown setting '" + name + "'");
		}
		Stored s = stored.get(name);
		if (s != null) {
			return s.value();
		}
		return fromProperties.getOrDefault(name, "");
	}

	/** Where {@link #effective} comes from: {@code console}, {@code properties} or {@code default}. */
	public String source(String name) {
		if (stored.containsKey(name)) {
			return "console";
		}
		return fromProperties.containsKey(name) ? "properties" : "default";
	}

	public QueryLimits queryLimits() {
		return new QueryLimits(longValue(QUERY_TIMEOUT_SECONDS), longValue(MAX_QUERIES_PER_USER),
				longValue(MAX_QUERIES_TOTAL), longValue(MAX_RESULT_ROWS), longValue(MAX_RESULT_MB) * 1024L * 1024L);
	}

	/** The largest scale factor of the TPCH Generator; 0 when it is turned off. */
	public long tpchMaxScaleFactor() {
		String v = effective(TPCH_MAX_SCALE_FACTOR);
		return v.isEmpty() ? DEFAULT_TPCH_MAX_SCALE_FACTOR : Long.parseLong(v);
	}

	private long longValue(String name) {
		String v = effective(name);
		return v.isEmpty() ? 0 : Long.parseLong(v);
	}

	/** Every setting with its value, where it comes from and what applies without one; for the console. */
	public List<Map<String, Object>> describe() {
		List<Map<String, Object>> out = new ArrayList<>();
		for (Definition d : ALL) {
			Map<String, Object> m = new LinkedHashMap<>();
			Stored s = stored.get(d.name());
			m.put("name", d.name());
			m.put("group", d.group());
			m.put("label", d.label());
			m.put("description", d.description());
			m.put("kind", d.kind().name());
			if (d.kind() == Kind.INTEGER) {
				m.put("min", d.min());
				m.put("max", d.max());
			}
			m.put("value", s != null ? s.value() : null);
			m.put("effective", effective(d.name()));
			m.put("source", source(d.name()));
			m.put("property", d.property());
			m.put("propertyValue", fromProperties.get(d.name()));
			m.put("default", d.defaultLabel());
			m.put("updatedAt", s != null && s.updatedAt() != null ? s.updatedAt().toString() : null);
			m.put("updatedBy", s != null ? s.updatedBy() : null);
			out.add(m);
		}
		return out;
	}

	/**
	 * Changes settings. {@code changes} maps a setting name to its new value; an empty or null value removes the
	 * console's value, so the one of {@code opencanard.properties} or the default applies again. Every value is
	 * checked before anything is stored: one invalid value changes nothing.
	 *
	 * @return problems met while applying the new values (they are stored all the same)
	 * @throws IllegalArgumentException for an unknown setting or an invalid value
	 */
	public synchronized List<String> update(Map<String, ?> changes, String by) throws SQLException {
		if (changes == null || changes.isEmpty()) {
			throw new IllegalArgumentException("Nothing to change: send {\"values\": {\"memory_limit\": \"4GB\", ...}}");
		}
		Map<String, String> clean = new LinkedHashMap<>();
		for (Map.Entry<String, ?> e : changes.entrySet()) {
			Definition d = definition(e.getKey());
			if (d == null) {
				throw new IllegalArgumentException("Unknown setting '" + e.getKey() + "'");
			}
			Object raw = e.getValue();
			if (raw != null && !(raw instanceof String) && !(raw instanceof Number)) {
				throw new IllegalArgumentException(d.label() + ": the value must be a string or a number");
			}
			String text = raw == null ? "" : raw instanceof Number ? numberText((Number) raw) : ((String) raw).trim();
			clean.put(d.name(), text.isEmpty() ? "" : normalize(d, text));
		}

		try (Connection c = duplicate()) {
			boolean auto = c.getAutoCommit();
			c.setAutoCommit(false);
			try {
				for (Map.Entry<String, String> e : clean.entrySet()) {
					try (PreparedStatement del = c.prepareStatement("DELETE FROM main.opencanard_settings WHERE name = ?")) {
						del.setString(1, e.getKey());
						del.executeUpdate();
					}
					if (!e.getValue().isEmpty()) {
						try (PreparedStatement ins = c.prepareStatement("INSERT INTO main.opencanard_settings"
								+ "(name, value, updated_at, updated_by) VALUES (?, ?, now(), ?)")) {
							ins.setString(1, e.getKey());
							ins.setString(2, e.getValue());
							ins.setString(3, by);
							ins.executeUpdate();
						}
					}
				}
				c.commit();
			} catch (SQLException ex) {
				c.rollback();
				throw ex;
			} finally {
				c.setAutoCommit(auto);
			}
		}
		reload();
		version.incrementAndGet();
		logger.info("[settings] '{}' changed {}; now {}", by, clean.keySet(), summary());

		List<String> problems = new ArrayList<>();
		for (Consumer<List<String>> l : listeners) {
			try {
				l.accept(problems);
			} catch (RuntimeException ex) {
				logger.error("[settings] applying the new settings failed", ex);
				problems.add("Applying the new settings failed: " + ex.getMessage());
			}
		}
		return problems;
	}

	/**
	 * Runs the DuckDB settings on a database instance (any connection to it; they hold for every connection to the
	 * same instance). A setting with no value goes back to DuckDB's default. The temporary directory gets the
	 * subfolder {@code instanceName}, created if needed.
	 *
	 * @param instanceName names the database, for its temp subfolder and the log (for example the file name)
	 * @throws SQLException when DuckDB refuses a value (for example after {@code lock_configuration})
	 */
	public void applyTo(Connection conn, String instanceName) throws SQLException {
		List<String> sql = statements(instanceName);
		try (Statement st = conn.createStatement()) {
			for (String s : sql) {
				st.execute(s);
			}
		}
		logger.debug("[settings] applied to {}: {}", instanceName, sql);
	}

	/** The statements {@link #applyTo} runs. */
	List<String> statements(String instanceName) throws SQLException {
		List<String> sql = new ArrayList<>();
		for (Definition d : ALL) {
			if (!d.duckdb()) {
				continue;
			}
			String v = effective(d.name());
			if (d.kind() == Kind.PATH && !v.isEmpty()) {
				Path dir = tempDirectory(v, instanceName);
				try {
					Files.createDirectories(dir);
				} catch (IOException e) {
					throw new SQLException("Cannot create the temporary directory " + dir + ": " + e.getMessage(), e);
				}
				v = dir.toString().replace("\\", "/");
			}
			if (v.isEmpty()) {
				// RESET threads keeps the current value in DuckDB 2.0: set the default explicitly
				sql.add(d.name().equals(THREADS) ? "SET threads = " + Runtime.getRuntime().availableProcessors()
						: "RESET " + d.name());
			} else if (d.kind() == Kind.INTEGER) {
				sql.add("SET " + d.name() + " = " + Long.parseLong(v));
			} else {
				sql.add("SET " + d.name() + " = " + literal(v));
			}
		}
		return sql;
	}

	/** {@code <temp_directory>/<instance name>}; a relative temp directory is inside the data directory. */
	Path tempDirectory(String value, String instanceName) {
		Path base = Paths.get(value);
		if (!base.isAbsolute()) {
			base = dataDir.resolve(base);
		}
		String sub = UNSAFE_NAME.matcher(instanceName == null || instanceName.isBlank() ? "database" : instanceName)
				.replaceAll("_");
		return base.normalize().resolve(sub);
	}

	/**
	 * Checks a value and gives it the form it is stored in.
	 *
	 * @throws IllegalArgumentException with a message for the admin
	 */
	String normalize(Definition d, String value) {
		String v = value.trim();
		switch (d.kind()) {
		case INTEGER: {
			long n;
			try {
				n = Long.parseLong(v);
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException(d.label() + ": '" + value + "' is not a whole number");
			}
			if (n < d.min() || n > d.max()) {
				throw new IllegalArgumentException(d.label() + ": must be between " + d.min() + " and " + d.max());
			}
			return Long.toString(n);
		}
		case SIZE: {
			if (!SIZE.matcher(v).matches()) {
				throw new IllegalArgumentException(d.label() + ": '" + value
						+ "' is not a size. Use a number and a unit, such as 4GB, 512MB or 50%");
			}
			checkWithDuckDB(d, v);
			return v;
		}
		case PATH: {
			if (v.length() > 1024 || v.indexOf('\0') >= 0 || v.indexOf('\'') >= 0) {
				throw new IllegalArgumentException(d.label() + ": not a usable path");
			}
			Path probe;
			try {
				probe = tempDirectory(v, "check");
			} catch (InvalidPathException e) {
				throw new IllegalArgumentException(d.label() + ": not a valid path (" + e.getMessage() + ")");
			}
			Path base = probe.getParent();
			try {
				Files.createDirectories(base);
			} catch (IOException | SecurityException e) {
				throw new IllegalArgumentException(d.label() + ": the server cannot create " + base + " (" + e + ")");
			}
			if (!Files.isWritable(base)) {
				throw new IllegalArgumentException(d.label() + ": the server cannot write to " + base);
			}
			return v;
		}
		default:
			throw new IllegalStateException(d.kind().name());
		}
	}

	/** Lets DuckDB itself judge a size, on a throwaway in-memory database. */
	private static void checkWithDuckDB(Definition d, String v) {
		try (Connection c = DriverManager.getConnection("jdbc:duckdb:"); Statement st = c.createStatement()) {
			st.execute("SET " + d.name() + " = " + literal(v));
		} catch (SQLException e) {
			throw new IllegalArgumentException(d.label() + ": DuckDB does not accept '" + v + "' (" + e.getMessage()
					+ ")");
		}
	}

	private String property(Definition d) {
		if (properties == null || d.property() == null) {
			return null;
		}
		String v;
		try {
			v = properties.apply(d.property());
		} catch (RuntimeException e) {
			return null;
		}
		return v == null || v.isBlank() ? null : v.trim();
	}

	private String summary() {
		StringBuilder b = new StringBuilder();
		for (Definition d : ALL) {
			String v = effective(d.name());
			b.append(b.length() == 0 ? "" : ", ").append(d.name()).append('=')
					.append(v.isEmpty() ? "(default)" : v);
		}
		return b.toString();
	}

	private static String numberText(Number n) {
		double v = n.doubleValue();
		return v == Math.rint(v) && !Double.isInfinite(v) ? Long.toString(n.longValue()) : n.toString();
	}

	private static String literal(String v) {
		return "'" + v.replace("'", "''") + "'";
	}

	private Connection duplicate() throws SQLException {
		return ((DuckDBConnection) metadatadb).duplicate();
	}
}
