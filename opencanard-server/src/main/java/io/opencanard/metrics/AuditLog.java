package io.opencanard.metrics;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Who did what, as one JSON object per line on the log4j logger {@value #LOGGER} (#29). The shipped
 * {@code conf/log4j2.xml} sends it to {@code logs/audit.log} only, apart from the server log.
 * <p>
 * Events ({@code "event"}): {@code login} (sign-in with a password: channel, user, address, result),
 * {@code admin} (a change through the REST API: user, method, path, HTTP status; user, role, privilege, settings,
 * extension, storage and source changes), {@code shutdown}, and {@code query} (user, protocol, status, duration and,
 * depending on {@code audit.query.text}, the SQL). Passwords and secrets are never written: request bodies are not
 * logged.
 */
public final class AuditLog {

	public static final String LOGGER = "opencanard.audit";

	/** How much of a query's SQL the audit log keeps ({@code audit.query.text}). */
	public enum QueryText {
		OFF, TRUNCATED, FULL;

		/** The value of {@code audit.query.text}: off, truncated (default) or full. */
		public static QueryText parse(String value) {
			if (value == null || value.isBlank()) {
				return TRUNCATED;
			}
			try {
				return valueOf(value.trim().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				return TRUNCATED;
			}
		}
	}

	/** Characters of SQL kept with {@link QueryText#TRUNCATED}. */
	static final int TRUNCATED_SQL = 200;

	private static final Logger audit = LogManager.getLogger(LOGGER);
	private static final ObjectMapper JSON = new ObjectMapper();
	private static volatile QueryText queryText = QueryText.TRUNCATED;
	private static volatile boolean queries = true;

	private AuditLog() {
	}

	/**
	 * @param text       how much SQL to keep
	 * @param logQueries false to leave queries out of the audit log (property {@code audit.queries})
	 */
	public static void configure(QueryText text, boolean logQueries) {
		queryText = text;
		queries = logQueries;
	}

	public static void login(String channel, String user, String address, boolean success) {
		Map<String, Object> e = event("login");
		e.put("channel", channel);
		e.put("user", user);
		e.put("address", address);
		e.put("result", success ? "success" : "failure");
		write(e);
	}

	/** A sign-in refused without checking the password (for example, locked after too many failures). */
	public static void loginRefused(String channel, String user, String address, String reason) {
		Map<String, Object> e = event("login");
		e.put("channel", channel);
		e.put("user", user);
		e.put("address", address);
		e.put("result", "refused");
		e.put("reason", reason);
		write(e);
	}

	public static void adminChange(String user, String address, String method, String path, int status) {
		Map<String, Object> e = event("admin");
		e.put("user", user);
		e.put("address", address);
		e.put("method", method);
		e.put("path", path);
		e.put("status", status);
		write(e);
	}

	public static void shutdown(String user, String address) {
		Map<String, Object> e = event("shutdown");
		e.put("user", user);
		e.put("address", address);
		write(e);
	}

	/**
	 * @param rows rows sent to the client, or a negative number when not counted
	 */
	public static void query(String user, String protocol, String status, long durationMs, long rows, String sql) {
		if (!queries) {
			return;
		}
		Map<String, Object> e = event("query");
		e.put("user", user);
		e.put("protocol", protocol);
		e.put("status", status);
		e.put("durationMs", durationMs);
		if (rows >= 0) {
			e.put("rows", rows);
		}
		String text = sqlFor(sql, queryText);
		if (text != null) {
			e.put("sql", text);
		}
		write(e);
	}

	static String sqlFor(String sql, QueryText mode) {
		if (sql == null || mode == QueryText.OFF) {
			return null;
		}
		if (mode == QueryText.FULL || sql.length() <= TRUNCATED_SQL) {
			return sql;
		}
		return sql.substring(0, TRUNCATED_SQL) + "…";
	}

	private static Map<String, Object> event(String name) {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("time", Instant.now().toString());
		e.put("event", name);
		return e;
	}

	private static void write(Map<String, Object> event) {
		if (!audit.isInfoEnabled()) {
			return;
		}
		try {
			audit.info(JSON.writeValueAsString(event));
		} catch (JsonProcessingException e) {
			audit.warn("{\"event\":\"error\",\"message\":\"cannot write an audit event\"}");
		}
	}
}
