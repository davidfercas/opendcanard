package io.opencanard.sources;

import java.sql.Timestamp;

/**
 * One external source of a user, a row of {@code opencanard_sources} (#39). The password is kept encrypted
 * ({@code passwordEncrypted}) and never leaves the server.
 *
 * @param host     MySQL / PostgreSQL server; null for a file
 * @param port     MySQL / PostgreSQL port; null for a file
 * @param database MySQL / PostgreSQL database
 * @param username MySQL / PostgreSQL user
 * @param path     SQLite file, or Delta table location ({@code s3://...} or a directory)
 * @param readOnly attached with {@code READ_ONLY}; always true for Delta
 */
public record Source(String login, String name, SourceType type, String host, Integer port, String database,
		String username, String path, boolean readOnly, String passwordEncrypted, Timestamp createdAt,
		Timestamp updatedAt) {

	public boolean hasPassword() {
		return passwordEncrypted != null && !passwordEncrypted.isEmpty();
	}
}
