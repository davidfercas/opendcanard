package io.opencanard.rest;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.console.QueryRunner;
import io.opencanard.query.QueryLimitException;
import io.opencanard.query.RunningQueries;
import io.opencanard.settings.ServerSettings;
import io.opencanard.sources.Source;
import io.opencanard.user.UserConnections;

/**
 * Options › TPCH Generator (#49): fills one of the user's own DuckDB databases with the TPC-H tables, using
 * {@code CALL dbgen(...)} of DuckDB's {@code tpch} extension.
 * <p>
 * Available only to users who are not admins (the metadata database is only for admin purposes), are not
 * {@code READ_ONLY}, and have {@code tpch} loaded in their database: installed by an admin and ticked in Options › Load
 * Extensions (privilege {@code LOAD_EXTENSIONS}), or built into DuckDB. The scale factor is limited by the setting
 * {@code tpch_max_scale_factor}; 0 turns the generator off.
 * <p>
 * The generation runs like a console query: it shows in Running queries, can be killed, and follows the query
 * timeout and the other limits of the user.
 */
public class TpchController {

	private static final Logger logger = LogManager.getLogger(TpchController.class);

	public static final String EXTENSION = "tpch";
	public static final String DEFAULT_SCHEMA = "tpch";
	/** The tables {@code dbgen} creates. */
	public static final List<String> TABLES = List.of("customer", "lineitem", "nation", "orders", "part", "partsupp",
			"region", "supplier");
	/** Schema names the user may type: an identifier, nothing to quote around. */
	private static final Pattern SCHEMA = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
	/** More decimals than this make no sense for a scale factor. */
	private static final int MAX_DECIMALS = 4;

	private final UserConnections userConnections;
	private final RunningQueries runningQueries;
	private final ServerSettings settings;

	public TpchController(UserConnections userConnections, RunningQueries runningQueries, ServerSettings settings) {
		this.userConnections = userConnections;
		this.runningQueries = runningQueries;
		this.settings = settings;
	}

	@OpenApi(path = "/api/tpch", methods = HttpMethod.GET, summary = "TPCH Generator: availability and targets",
			description = "Whether the signed-in user may generate TPC-H data, and why not: {available, reason, "
					+ "maxScaleFactor, defaultSchema, tables, databases: [{name, existing: {schema: [tables]}}]}. "
					+ "'databases' are the user's own DuckDB databases it can write to; 'existing' lists, per schema, "
					+ "the TPC-H tables already there.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			responses = { @OpenApiResponse(status = "200", content = @OpenApiContent(from = Map.class)),
					@OpenApiResponse(status = "401", description = "Missing or invalid credentials") })
	public void status(Context ctx) {
		String login = login(ctx);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("maxScaleFactor", settings.tpchMaxScaleFactor());
		out.put("defaultSchema", DEFAULT_SCHEMA);
		out.put("tables", TABLES);
		out.put("databases", List.of());
		try {
			String reason = reasonWithoutDatabase(login);
			if (reason == null) {
				try (Connection conn = userConnections.open(login)) {
					// opening the database loads the user's extensions, so the check below is current
					reason = reasonWithDatabase(login);
					if (reason == null) {
						List<Map<String, Object>> databases = targets(conn, login);
						if (databases.isEmpty()) {
							reason = "You have no database you can write to";
						}
						out.put("databases", databases);
					}
				}
			}
			out.put("available", reason == null);
			out.put("reason", reason);
			ctx.json(out);
		} catch (UserConnections.NoDatabaseException e) {
			out.put("available", false);
			out.put("reason", e.getMessage());
			ctx.json(out);
		} catch (Exception e) {
			logger.warn("[tpch] cannot tell whether '{}' may generate TPC-H data: {}", login, e.getMessage());
			error(ctx, 500, "Cannot check the TPCH Generator: " + e.getMessage());
		}
	}

	@OpenApi(path = "/api/tpch", methods = HttpMethod.POST, summary = "TPCH Generator: generate TPC-H data",
			description = "Creates the schema if needed and runs CALL dbgen(sf, catalog, schema) in one of the user's "
					+ "own databases. Body: {catalog, schema (default 'tpch'), scaleFactor (0 creates empty tables), "
					+ "replace, queryId}. If TPC-H tables are already in that schema the call answers 409 with "
					+ "'existing', unless 'replace' is true, which drops them first. Runs like a console query: it shows "
					+ "in Running queries and can be killed with queryId. Answers {catalog, schema, scaleFactor, "
					+ "elapsedMs, tables: [{name, rows}]}.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			requestBody = @OpenApiRequestBody(required = true, content = @OpenApiContent(from = Map.class)),
			responses = { @OpenApiResponse(status = "200", content = @OpenApiContent(from = Map.class)),
					@OpenApiResponse(status = "400", description = "Invalid value, or dbgen failed or was cancelled"),
					@OpenApiResponse(status = "401", description = "Missing or invalid credentials"),
					@OpenApiResponse(status = "403", description = "The generator is not available to the user; 'error' says why"),
					@OpenApiResponse(status = "409", description = "TPC-H tables already exist there: {error, existing}"),
					@OpenApiResponse(status = "429", description = "Too many queries running") })
	public void generate(Context ctx) {
		String login = login(ctx);
		Map<String, Object> body = AdminController.body(ctx);
		String catalog = AdminController.string(body, "catalog");
		String schema = AdminController.string(body, "schema");
		if (schema == null || schema.isBlank()) {
			schema = DEFAULT_SCHEMA;
		}
		schema = schema.trim();
		boolean replace = Boolean.TRUE.equals(body.get("replace"));
		String queryId = AdminController.string(body, "queryId");

		if (catalog == null || catalog.isBlank()) {
			error(ctx, 400, "Choose the database to fill");
			return;
		}
		if (!SCHEMA.matcher(schema).matches()) {
			error(ctx, 400, "The schema may only have letters, digits and '_', and must not start with a digit");
			return;
		}
		BigDecimal sf;
		try {
			sf = scaleFactor(body.get("scaleFactor"), settings.tpchMaxScaleFactor());
		} catch (IllegalArgumentException e) {
			error(ctx, 400, e.getMessage());
			return;
		}

		try {
			String reason = reasonWithoutDatabase(login);
			if (reason != null) {
				error(ctx, 403, reason);
				return;
			}
			try (Connection conn = userConnections.open(login)) {
				reason = reasonWithDatabase(login);
				if (reason != null) {
					error(ctx, 403, reason);
					return;
				}
				Map<String, Object> target = null;
				for (Map<String, Object> db : targets(conn, login)) {
					if (catalog.equals(db.get("name"))) {
						target = db;
					}
				}
				if (target == null) {
					error(ctx, 400, "'" + catalog + "' is not one of your databases you can write to");
					return;
				}
				List<String> existing = existingTables(conn, catalog, schema);
				if (!existing.isEmpty() && !replace) {
					Map<String, Object> conflict = new LinkedHashMap<>();
					conflict.put("error", "TPC-H tables are already in " + catalog + "." + schema + ": "
							+ String.join(", ", existing) + ". Replace them, or pick another schema.");
					conflict.put("existing", existing);
					ctx.status(409).json(conflict);
					return;
				}

				String sql = script(catalog, schema, sf, existing);
				logger.info("[tpch] '{}' generates TPC-H sf {} in {}.{}{}", login, sf.toPlainString(), catalog, schema,
						existing.isEmpty() ? "" : " replacing " + existing);
				RunningQueries.Query running = runningQueries.start(login, RunningQueries.Source.CONSOLE, sql, queryId);
				Map<String, Object> result;
				try {
					result = QueryRunner.run(conn, sql, 1, running,
							statement -> userConnections.recordTableChanges(conn, login, statement));
				} finally {
					runningQueries.finish(running);
				}
				// dbgen creates the tables itself: record them as created by the user, as a CREATE TABLE would (#43)
				for (String table : TABLES) {
					userConnections.recordTableChanges(conn, login,
							"CREATE TABLE " + ident(catalog) + "." + ident(schema) + "." + ident(table) + " (x INTEGER)");
				}

				Map<String, Object> out = new LinkedHashMap<>();
				out.put("catalog", catalog);
				out.put("schema", schema);
				out.put("scaleFactor", sf);
				out.put("elapsedMs", result.get("elapsedMs"));
				out.put("tables", rowCounts(conn, catalog, schema));
				logger.info("[tpch] '{}' generated TPC-H sf {} in {}.{} in {} ms", login, sf.toPlainString(), catalog,
						schema, result.get("elapsedMs"));
				ctx.json(out);
			}
		} catch (UserConnections.NoDatabaseException e) {
			error(ctx, 403, e.getMessage());
		} catch (QueryLimitException e) {
			error(ctx, 429, e.getMessage());
		} catch (SQLException e) {
			logger.info("[tpch] generation of '{}' failed: {}", login, e.getMessage());
			Map<String, Object> failed = new LinkedHashMap<>();
			failed.put("error", e.getMessage());
			if ("57014".equals(e.getSQLState())) {
				failed.put("cancelled", true);
			}
			ctx.status(400).json(failed);
		} catch (Exception e) {
			logger.error("[tpch] generation of '{}' crashed", login, e);
			error(ctx, 500, "Unexpected error: " + e);
		}
	}

	// ----- availability -----

	/** Why the user cannot use the generator, from what is known without opening its database; null when it may. */
	private String reasonWithoutDatabase(String login) throws SQLException {
		if (userConnections.worksOnMetadata(login)) {
			return "Admins work on the metadata database, which is only for admin purposes. "
					+ "Sign in as a regular user to generate TPC-H data.";
		}
		if (settings.tpchMaxScaleFactor() <= 0) {
			return "An admin turned the TPCH Generator off (Administration › DuckDB settings)";
		}
		if (userConnections.isReadOnly(login)) {
			return "Your account is read-only (READ_ONLY), and the generator writes tables";
		}
		return null;
	}

	/**
	 * Why the user cannot use the generator, once its database is open (which loads its extensions); null when it may.
	 */
	private String reasonWithDatabase(String login) throws SQLException {
		Map<String, Object> tpch = null;
		for (Map<String, Object> e : userConnections.extensions().list(login)) {
			if (EXTENSION.equals(e.get("name"))) {
				tpch = e;
			}
		}
		if (tpch == null) {
			return "The tpch extension is not installed: an admin installs it in Administration › Install Extensions";
		}
		if (!Boolean.TRUE.equals(tpch.get("loaded"))) {
			if (!userConnections.extensions().allowed(login)) {
				return "The tpch extension is not loaded in your database. Loading extensions needs the privilege "
						+ "LOAD_EXTENSIONS: ask an admin";
			}
			return "Load the tpch extension in Options › Load Extensions first";
		}
		return null;
	}

	// ----- databases and tables -----

	/**
	 * The user's own DuckDB databases it can write to, with the TPC-H tables already in each schema. Attached
	 * external sources (MySQL, PostgreSQL, SQLite, Delta) are left out.
	 */
	private List<Map<String, Object>> targets(Connection conn, String login) throws SQLException {
		Set<String> sources = new HashSet<>();
		for (Source s : userConnections.sources().list(login)) {
			sources.add(s.name());
		}
		List<String> names = new ArrayList<>();
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT database_name FROM duckdb_databases() "
						+ "WHERE NOT internal AND NOT readonly AND type = 'duckdb' ORDER BY database_name")) {
			while (rs.next()) {
				String name = rs.getString(1);
				if (!sources.contains(name) && !"memory".equals(name)) {
					names.add(name);
				}
			}
		}
		// database -> schema -> TPC-H tables there
		Map<String, Map<String, List<String>>> existing = new TreeMap<>();
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT database_name, schema_name, table_name FROM duckdb_tables() "
						+ "WHERE NOT internal AND table_name IN (" + inList() + ") ORDER BY 1, 2, 3")) {
			while (rs.next()) {
				existing.computeIfAbsent(rs.getString(1), k -> new TreeMap<>())
						.computeIfAbsent(rs.getString(2), k -> new ArrayList<>()).add(rs.getString(3));
			}
		}
		List<Map<String, Object>> out = new ArrayList<>();
		for (String name : names) {
			Map<String, Object> db = new LinkedHashMap<>();
			db.put("name", name);
			db.put("existing", existing.getOrDefault(name, Map.of()));
			out.add(db);
		}
		return out;
	}

	/** The TPC-H tables already in {@code catalog.schema}. */
	private static List<String> existingTables(Connection conn, String catalog, String schema) throws SQLException {
		List<String> out = new ArrayList<>();
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT table_name FROM duckdb_tables() WHERE database_name = "
						+ literal(catalog) + " AND schema_name = " + literal(schema) + " AND table_name IN ("
						+ inList() + ") ORDER BY 1")) {
			while (rs.next()) {
				out.add(rs.getString(1));
			}
		}
		return out;
	}

	/** Rows of each TPC-H table in {@code catalog.schema}, in the order of {@link #TABLES}. */
	private static List<Map<String, Object>> rowCounts(Connection conn, String catalog, String schema)
			throws SQLException {
		Map<String, Long> rows = new LinkedHashMap<>();
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT table_name, estimated_size FROM duckdb_tables() WHERE "
						+ "database_name = " + literal(catalog) + " AND schema_name = " + literal(schema)
						+ " AND table_name IN (" + inList() + ")")) {
			while (rs.next()) {
				rows.put(rs.getString(1), rs.getLong(2));
			}
		}
		List<Map<String, Object>> out = new ArrayList<>();
		for (String table : TABLES) {
			if (rows.containsKey(table)) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("name", table);
				m.put("rows", rows.get(table));
				out.add(m);
			}
		}
		return out;
	}

	// ----- SQL -----

	/**
	 * The statements to run: create the schema, drop the TPC-H tables already there (only when the user chose to
	 * replace them), then {@code dbgen}.
	 */
	static String script(String catalog, String schema, BigDecimal sf, List<String> drop) {
		StringBuilder sql = new StringBuilder();
		sql.append("CREATE SCHEMA IF NOT EXISTS ").append(ident(catalog)).append('.').append(ident(schema)).append(";\n");
		for (String table : drop) {
			sql.append("DROP TABLE IF EXISTS ").append(ident(catalog)).append('.').append(ident(schema)).append('.')
					.append(ident(table)).append(";\n");
		}
		sql.append("CALL dbgen(sf = ").append(sf.toPlainString()).append(", catalog = ").append(literal(catalog))
				.append(", schema = ").append(literal(schema)).append(");");
		return sql.toString();
	}

	/**
	 * The scale factor of the request: a number from 0 (empty tables) to {@code max}, with at most
	 * {@value #MAX_DECIMALS} decimals.
	 */
	static BigDecimal scaleFactor(Object value, long max) {
		if (value == null || (value instanceof String && ((String) value).isBlank())) {
			throw new IllegalArgumentException("Type a scale factor, for example 0.1");
		}
		BigDecimal sf;
		try {
			sf = new BigDecimal(value instanceof Number ? value.toString() : ((String) value).trim());
		} catch (NumberFormatException | ClassCastException e) {
			throw new IllegalArgumentException("The scale factor must be a number, for example 0.1");
		}
		if (sf.signum() < 0) {
			throw new IllegalArgumentException("The scale factor cannot be negative");
		}
		if (sf.compareTo(BigDecimal.valueOf(max)) > 0) {
			throw new IllegalArgumentException("The scale factor can be at most " + max + " (set by an admin)");
		}
		sf = sf.stripTrailingZeros();
		if (sf.scale() > MAX_DECIMALS) {
			throw new IllegalArgumentException("Use at most " + MAX_DECIMALS + " decimals in the scale factor");
		}
		return sf.scale() < 0 ? sf.setScale(0) : sf;
	}

	private static String inList() {
		StringBuilder b = new StringBuilder();
		for (String t : TABLES) {
			if (b.length() > 0) {
				b.append(", ");
			}
			b.append(literal(t));
		}
		return b.toString();
	}

	private static String ident(String name) {
		return '"' + name.replace("\"", "\"\"") + '"';
	}

	private static String literal(String value) {
		return "'" + value.replace("'", "''") + "'";
	}

	private static String login(Context ctx) {
		return ctx.attribute("username");
	}

	private static void error(Context ctx, int status, String message) {
		ctx.status(status);
		ctx.json(Map.of("error", message == null ? "Unknown error" : message));
	}
}
