package io.opencanard.user;

import java.sql.Connection;

/**
 * Work done on a user's database when it is opened, after the server settings and the user's extensions and before
 * {@link DuckDBSandbox} locks it: once locked, DuckDB refuses {@code LOAD} and {@code ATTACH}. Used for the user's
 * external sources (#39), which are attached here.
 * <p>
 * The {@link #fingerprint} is part of {@link UserDatabases.Profile}: when it changes (a source was added, changed or
 * removed), the database is opened again on the user's next connection. It must not reveal secrets: it is logged.
 */
public interface PreLock {

	/** Nothing to do. */
	PreLock NONE = new PreLock() {
		@Override
		public String fingerprint() {
			return "";
		}

		@Override
		public void apply(Connection conn) {
		}
	};

	/** Changes when what {@link #apply} does changes; safe to log. */
	String fingerprint();

	/**
	 * Runs on the database before the lock. Must not throw for a single source that fails: it records the problem and
	 * goes on, so the user can still open its database.
	 */
	void apply(Connection conn);
}
