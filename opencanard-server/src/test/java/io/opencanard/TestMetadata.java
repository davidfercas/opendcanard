package io.opencanard;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import io.opencanard.user.PrivilegeRepository;
import io.opencanard.user.RoleRepository;
import io.opencanard.user.UserRepository;

/**
 * An in-memory metadata database for tests: the users, roles and privilege tables of the server, and the built-in
 * roles {@code admin} and {@code user}.
 */
public final class TestMetadata {

	/** Cost 4: fast in tests; the server checks hashes of any cost. */
	private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(4);

	private TestMetadata() {
	}

	public static Connection create() throws SQLException {
		Connection c = DriverManager.getConnection("jdbc:duckdb:");
		try (Statement st = c.createStatement()) {
			st.execute(UserRepository.CREATE_TABLE);
			st.execute(RoleRepository.CREATE_ROLES_TABLE);
			st.execute(RoleRepository.CREATE_USER_ROLES_TABLE);
			st.execute(PrivilegeRepository.CREATE_USER_PRIVILEGES_TABLE);
			st.execute(PrivilegeRepository.CREATE_ROLE_PRIVILEGES_TABLE);
		}
		RoleRepository roles = new RoleRepository();
		roles.insertIfMissing(c, "admin", "Administrators");
		roles.insertIfMissing(c, "user", "Regular users");
		return c;
	}

	/** Adds a user with a bcrypt hash of {@code password} and the given roles. */
	public static void addUser(Connection c, String username, String password, String... roles) throws Exception {
		new UserRepository().insert(c, username, ENCODER.encode(password));
		new RoleRepository().setRoles(c, username, java.util.List.of(roles));
	}

	public static void deleteUser(Connection c, String username) throws Exception {
		new UserRepository().delete(c, username);
	}

	/** Records a password change at {@code epochMs}, as {@code UserService} does. */
	public static void passwordChangedAt(Connection c, String username, long epochMs) throws SQLException {
		try (PreparedStatement ps = c
				.prepareStatement("UPDATE opencanard_users SET password_changed_ms = ? WHERE username = ?")) {
			ps.setLong(1, epochMs);
			ps.setString(2, username);
			ps.executeUpdate();
		}
	}
}
