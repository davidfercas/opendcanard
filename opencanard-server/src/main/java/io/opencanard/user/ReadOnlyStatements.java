package io.opencanard.user;

import java.util.Locale;
import java.util.Set;

import io.opencanard.console.SqlSplitter;

/**
 * The statements a user with the privilege {@link Privileges#READ_ONLY} may run (#13).
 * <p>
 * The database of such a user is opened read-only, so DuckDB already refuses every change to it. What it does not
 * refuse is writing <i>files</i>: {@code COPY ... TO} and {@code EXPORT DATABASE} into the user's S3 storages or the
 * directories of {@code sandbox.allowed.directories}. This allow-list closes that: every statement of the script must
 * start with one of {@link #ALLOWED} (after comments and opening parentheses); {@code EXPLAIN [ANALYZE]} is checked
 * on the statement it explains. Anything else, including {@code COPY}, {@code EXPORT}, {@code CALL},
 * {@code PREPARE} / {@code EXECUTE} (which could hide one) and {@code ATTACH}, is refused.
 */
public final class ReadOnlyStatements {

	/** First keywords of the statements a read-only user may run. */
	static final Set<String> ALLOWED = Set.of("SELECT", "WITH", "FROM", "VALUES", "TABLE", "DESCRIBE", "DESC", "SHOW",
			"SUMMARIZE", "PRAGMA", "PIVOT", "UNPIVOT", "USE", "SET", "RESET", "BEGIN", "START", "COMMIT", "ROLLBACK",
			"ABORT", "END", "EXPLAIN");

	private ReadOnlyStatements() {
	}

	/**
	 * The first statement of {@code sql} (a statement or a script) that a read-only user may not run, or {@code null}
	 * when all of them are allowed.
	 */
	public static String firstRefused(String sql) {
		for (String statement : SqlSplitter.split(sql)) {
			if (!allowed(statement)) {
				return statement;
			}
		}
		return null;
	}

	/** Whether one statement (without its {@code ;}) may run. */
	static boolean allowed(String statement) {
		String rest = statement;
		while (true) {
			int start = skipNoise(rest, 0);
			int end = start;
			while (end < rest.length() && Character.isLetter(rest.charAt(end))) {
				end++;
			}
			String keyword = rest.substring(start, end).toUpperCase(Locale.ROOT);
			if (keyword.isEmpty()) {
				return start >= rest.length(); // nothing but comments: harmless; anything else: refuse
			}
			if (!ALLOWED.contains(keyword)) {
				return false;
			}
			if (!keyword.equals("EXPLAIN")) {
				return true;
			}
			// EXPLAIN [ANALYZE] <statement>: EXPLAIN ANALYZE runs the statement, so check that one
			rest = rest.substring(end);
			int next = skipNoise(rest, 0);
			if (rest.regionMatches(true, next, "ANALYZE", 0, 7)
					&& (next + 7 == rest.length() || !Character.isLetter(rest.charAt(next + 7)))) {
				rest = rest.substring(next + 7);
			} else if (rest.regionMatches(true, next, "ANALYSE", 0, 7)
					&& (next + 7 == rest.length() || !Character.isLetter(rest.charAt(next + 7)))) {
				rest = rest.substring(next + 7);
			}
		}
	}

	/** The index of the first character that is not whitespace, a comment or an opening parenthesis. */
	private static int skipNoise(String s, int from) {
		int i = from;
		int n = s.length();
		while (i < n) {
			char c = s.charAt(i);
			if (Character.isWhitespace(c) || c == '(') {
				i++;
			} else if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
				int eol = s.indexOf('\n', i);
				i = eol < 0 ? n : eol + 1;
			} else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
				int close = s.indexOf("*/", i + 2);
				i = close < 0 ? n : close + 2;
			} else {
				break;
			}
		}
		return i;
	}
}
