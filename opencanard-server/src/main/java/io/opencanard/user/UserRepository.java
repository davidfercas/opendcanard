package io.opencanard.user;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * The table {@code opencanard_users} of the metadata database (username, password hash, creation date, last password
 * change, last "sign out everywhere"). The roles of a user live in {@code opencanard_user_roles}, see {@link RoleRepository}.
 */
public class UserRepository {

	public static final String CREATE_TABLE = "CREATE TABLE opencanard_users(" //
			+ "username VARCHAR PRIMARY KEY, " //
			+ "password_hash VARCHAR NOT NULL, " //
			+ "created_at TIMESTAMP NOT NULL DEFAULT now(), " //
			+ "password_changed_ms BIGINT, " //
			+ "tokens_valid_after_ms BIGINT)";

	/**
	 * Adds {@code password_changed_ms} to a users table created by an earlier version (#45). Epoch milliseconds, so it
	 * compares with the {@code iat} of a JWT without time zone conversions; {@code NULL} means never changed.
	 */
	public static final String ADD_PASSWORD_CHANGED_COLUMN = "ALTER TABLE opencanard_users "
			+ "ADD COLUMN IF NOT EXISTS password_changed_ms BIGINT";

	/**
	 * Adds {@code tokens_valid_after_ms} (#28): when every session of the user was ended ("sign out everywhere"),
	 * epoch milliseconds; {@code NULL} means never.
	 */
	public static final String ADD_TOKENS_VALID_AFTER_COLUMN = "ALTER TABLE opencanard_users "
			+ "ADD COLUMN IF NOT EXISTS tokens_valid_after_ms BIGINT";

	private final RoleRepository roles = new RoleRepository();

	/** Brings an existing {@code opencanard_users} table up to date. Idempotent. */
	public static void migrate(Connection metadatadb) throws SQLException {
		try (Statement st = metadatadb.createStatement()) {
			st.execute(ADD_PASSWORD_CHANGED_COLUMN);
			st.execute(ADD_TOKENS_VALID_AFTER_COLUMN);
		}
	}

	/** The user with its roles, or {@code null}. */
	public User getUser(Connection metadatadb, String username) throws Exception {
		String sql = "SELECT username, password_hash, password_changed_ms, tokens_valid_after_ms "
				+ "FROM main.opencanard_users WHERE username = ?;";
		String user;
		String passwordHash;
		Long changedMs;
		Long validAfterMs;
		try (PreparedStatement stmt = metadatadb.prepareStatement(sql)) {
			stmt.setString(1, username);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next()) {
					return null;
				}
				user = rs.getString("username");
				passwordHash = rs.getString("password_hash");
				long ms = rs.getLong("password_changed_ms");
				changedMs = rs.wasNull() ? null : ms;
				long after = rs.getLong("tokens_valid_after_ms");
				validAfterMs = rs.wasNull() ? null : after;
			}
		}
		return new User(user, passwordHash, roles.rolesOf(metadatadb, user), changedMs, validAfterMs);
	}

	/** Inserts a user (without roles); created_at is always set to now(). */
	public void insert(Connection metadatadb, String username, String passwordHash) throws Exception {
		String sql = "INSERT INTO main.opencanard_users(username, password_hash, created_at) VALUES (?, ?, now());";
		try (PreparedStatement stmt = metadatadb.prepareStatement(sql)) {
			stmt.setString(1, username);
			stmt.setString(2, passwordHash);
			stmt.executeUpdate();
		}
	}

	/**
	 * Replaces the password hash of a user and records when.
	 *
	 * @return whether the user exists
	 */
	public boolean updatePassword(Connection metadatadb, String username, String passwordHash, long changedMs)
			throws SQLException {
		String sql = "UPDATE main.opencanard_users SET password_hash = ?, password_changed_ms = ? WHERE username = ?;";
		try (PreparedStatement stmt = metadatadb.prepareStatement(sql)) {
			stmt.setString(1, passwordHash);
			stmt.setLong(2, changedMs);
			stmt.setString(3, username);
			return stmt.executeUpdate() > 0;
		}
	}

	/**
	 * Ends every session of a user: tokens issued before {@code validAfterMs} are refused (#28).
	 *
	 * @return whether the user exists
	 */
	public boolean revokeTokens(Connection metadatadb, String username, long validAfterMs) throws SQLException {
		String sql = "UPDATE main.opencanard_users SET tokens_valid_after_ms = ? WHERE username = ?;";
		try (PreparedStatement stmt = metadatadb.prepareStatement(sql)) {
			stmt.setLong(1, validAfterMs);
			stmt.setString(2, username);
			return stmt.executeUpdate() > 0;
		}
	}

	/** Removes a user and its role assignments. */
	public void delete(Connection metadatadb, String username) throws Exception {
		roles.deleteAssignments(metadatadb, username);
		try (PreparedStatement stmt = metadatadb
				.prepareStatement("DELETE FROM main.opencanard_users WHERE username = ?;")) {
			stmt.setString(1, username);
			stmt.executeUpdate();
		}
	}
}
