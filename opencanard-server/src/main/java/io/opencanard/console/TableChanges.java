package io.opencanard.console;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds which tables and views one SQL statement creates, changes, renames or drops, for the table details of the
 * web console (#43). DuckDB keeps no creator nor dates for its tables, so OpenCanard records them itself
 * ({@link TableHistory}) for the statements that go through it.
 * <p>
 * Recognised statements (keywords in any case, names quoted or not, with or without catalog and schema):
 * <ul>
 * <li>{@code CREATE [OR REPLACE] TABLE|VIEW [IF NOT EXISTS] name}: created (temporary ones are ignored);</li>
 * <li>{@code ALTER TABLE|VIEW [IF EXISTS] name RENAME TO new}: renamed; any other {@code ALTER}: changed;</li>
 * <li>{@code DROP TABLE|VIEW [IF EXISTS] name [, name ...]}: dropped;</li>
 * <li>{@code INSERT [OR REPLACE|OR IGNORE] INTO}, {@code UPDATE}, {@code DELETE FROM}, {@code TRUNCATE [TABLE]},
 * {@code MERGE INTO}, {@code COPY name FROM}, {@code COMMENT ON TABLE|VIEW|COLUMN}: changed.</li>
 * </ul>
 * Anything else (queries, {@code WITH ... INSERT}, {@code COPY ... TO}, other objects) gives no change. The parser
 * never fails: a statement it does not understand gives an empty list.
 */
public final class TableChanges {

	public enum Kind {
		/** CREATE or CREATE OR REPLACE: a new table, by whoever ran it. */
		CREATED,
		/** CREATE ... IF NOT EXISTS: created only if it was not there, so an existing creator is kept. */
		ENSURED,
		CHANGED, RENAMED, DROPPED
	}

	/**
	 * One change. {@code name} has 1 to 3 parts ({@code [table]}, {@code [schema or catalog, table]},
	 * {@code [catalog, schema, table]}), as written; {@code newName} is the new table name of a rename.
	 */
	public record Change(Kind kind, List<String> name, String newName) {
		public String table() {
			return name.get(name.size() - 1);
		}
	}

	private TableChanges() {
	}

	/** The changes of one statement (use {@link SqlSplitter#split} first for a script). */
	public static List<Change> of(String statement) {
		List<Change> out = new ArrayList<>();
		if (statement == null) {
			return out;
		}
		try {
			new Parser(tokens(statement)).statement(out);
		} catch (RuntimeException e) {
			// a statement we do not understand: no change recorded
			out.clear();
		}
		return out;
	}

	// ---------- tokens ----------

	/** A word (keyword or unquoted name), a quoted name, or a single punctuation character. */
	record Token(String text, boolean quoted) {
		boolean is(String keyword) {
			return !quoted && text.equalsIgnoreCase(keyword);
		}
	}

	static List<Token> tokens(String sql) {
		List<Token> out = new ArrayList<>();
		int n = sql.length();
		int i = 0;
		while (i < n) {
			char c = sql.charAt(i);
			if (Character.isWhitespace(c)) {
				i++;
			} else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
				while (i < n && sql.charAt(i) != '\n') {
					i++;
				}
			} else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
				int end = sql.indexOf("*/", i + 2);
				i = end < 0 ? n : end + 2;
			} else if (c == '"') {
				StringBuilder b = new StringBuilder();
				i++;
				while (i < n) {
					char q = sql.charAt(i);
					if (q == '"') {
						if (i + 1 < n && sql.charAt(i + 1) == '"') {
							b.append('"');
							i += 2;
							continue;
						}
						i++;
						break;
					}
					b.append(q);
					i++;
				}
				out.add(new Token(b.toString(), true));
			} else if (c == '\'') {
				// a string: its content is never a name
				i++;
				while (i < n) {
					if (sql.charAt(i) == '\'') {
						if (i + 1 < n && sql.charAt(i + 1) == '\'') {
							i += 2;
							continue;
						}
						i++;
						break;
					}
					i++;
				}
				out.add(new Token("'", false));
			} else if (Character.isLetterOrDigit(c) || c == '_') {
				int start = i;
				while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
					i++;
				}
				out.add(new Token(sql.substring(start, i), false));
			} else {
				out.add(new Token(String.valueOf(c), false));
				i++;
			}
		}
		return out;
	}

	// ---------- statements ----------

	private static final class Parser {
		private final List<Token> t;
		private int i;

		Parser(List<Token> tokens) {
			this.t = tokens;
		}

		private boolean at(String keyword) {
			return i < t.size() && t.get(i).is(keyword);
		}

		private boolean accept(String... keywords) {
			for (int k = 0; k < keywords.length; k++) {
				if (i + k >= t.size() || !t.get(i + k).is(keywords[k])) {
					return false;
				}
			}
			i += keywords.length;
			return true;
		}

		private void expect(String keyword) {
			if (!accept(keyword)) {
				throw new IllegalStateException("expected " + keyword);
			}
		}

		private String identifier() {
			if (i >= t.size()) {
				throw new IllegalStateException("expected a name");
			}
			Token k = t.get(i);
			if (!k.quoted() && !(Character.isLetter(k.text().charAt(0)) || k.text().charAt(0) == '_')) {
				throw new IllegalStateException("expected a name");
			}
			i++;
			return k.text();
		}

		/** name [. name [. name]] */
		private List<String> name() {
			List<String> parts = new ArrayList<>();
			parts.add(identifier());
			while (parts.size() < 4 && accept(".")) {
				parts.add(identifier());
			}
			if (parts.size() > 3) {
				throw new IllegalStateException("too many parts");
			}
			return parts;
		}

		void statement(List<Change> out) {
			if (accept("CREATE")) {
				create(out);
			} else if (accept("ALTER")) {
				if (!accept("TABLE") && !accept("VIEW")) {
					return;
				}
				accept("IF", "EXISTS");
				List<String> name = name();
				if (accept("RENAME", "TO")) {
					out.add(new Change(Kind.RENAMED, name, identifier()));
				} else {
					out.add(new Change(Kind.CHANGED, name, null));
				}
			} else if (accept("DROP")) {
				if (!accept("TABLE") && !accept("VIEW")) {
					return;
				}
				accept("IF", "EXISTS");
				do {
					out.add(new Change(Kind.DROPPED, name(), null));
				} while (accept(","));
			} else if (accept("INSERT")) {
				if (accept("OR")) {
					if (!accept("REPLACE") && !accept("IGNORE")) {
						return;
					}
				}
				expect("INTO");
				out.add(new Change(Kind.CHANGED, name(), null));
			} else if (accept("UPDATE")) {
				out.add(new Change(Kind.CHANGED, name(), null));
			} else if (accept("DELETE")) {
				expect("FROM");
				out.add(new Change(Kind.CHANGED, name(), null));
			} else if (accept("TRUNCATE")) {
				accept("TABLE");
				out.add(new Change(Kind.CHANGED, name(), null));
			} else if (accept("MERGE")) {
				expect("INTO");
				out.add(new Change(Kind.CHANGED, name(), null));
			} else if (accept("COPY")) {
				if (at("(")) {
					return; // COPY (query) TO ...
				}
				List<String> name = name();
				skipParentheses();
				if (accept("FROM")) {
					out.add(new Change(Kind.CHANGED, name, null));
				}
			} else if (accept("COMMENT")) {
				expect("ON");
				if (accept("TABLE") || accept("VIEW")) {
					out.add(new Change(Kind.CHANGED, name(), null));
				} else if (accept("COLUMN")) {
					List<String> parts = new ArrayList<>();
					parts.add(identifier());
					while (parts.size() < 5 && accept(".")) {
						parts.add(identifier());
					}
					if (parts.size() >= 2 && parts.size() <= 4) {
						out.add(new Change(Kind.CHANGED, parts.subList(0, parts.size() - 1), null));
					}
				}
			}
		}

		private void create(List<Change> out) {
			accept("OR", "REPLACE");
			if (at("TEMP") || at("TEMPORARY")) {
				return; // gone with the connection: nothing to remember
			}
			accept("PERSISTENT");
			if (!accept("TABLE") && !accept("VIEW")) {
				return;
			}
			boolean ifNotExists = accept("IF", "NOT", "EXISTS");
			out.add(new Change(ifNotExists ? Kind.ENSURED : Kind.CREATED, name(), null));
		}

		private void skipParentheses() {
			if (!accept("(")) {
				return;
			}
			int depth = 1;
			while (i < t.size() && depth > 0) {
				Token k = t.get(i++);
				if (k.is("(")) {
					depth++;
				} else if (k.is(")")) {
					depth--;
				}
			}
		}
	}
}
