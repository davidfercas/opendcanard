package io.opencanard.user;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

/**
 * The DuckDB extensions each user chose to load in their own database (#37).
 * <p>
 * Only users with the privilege {@link Privileges#LOAD_EXTENSIONS} (granted to them or to one of their roles) choose
 * extensions, from the ones an admin installed. The choice is stored in {@code opencanard_user_extensions} and
 * {@link #loadInto} loads the chosen extensions every time {@link UserConnections} hands out a connection, so they
 * are there from the user's first query after logging in or after a restart. {@code LOAD} of an extension that is
 * already loaded returns at once.
 * <p>
 * DuckDB cannot unload an extension: one the user disables, or every one when the privilege is revoked, stays loaded
 * until the user's database is next opened.
 *
 * <pre>
 * opencanard_user_extensions  username VARCHAR, extension VARCHAR, enabled_at TIMESTAMP, PRIMARY KEY (username, extension)
 * </pre>
 */
public class UserExtensions {

	private static final Logger logger = LogManager.getLogger(UserExtensions.class);

	public static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS opencanard_user_extensions(" //
			+ "username VARCHAR NOT NULL, " //
			+ "extension VARCHAR NOT NULL, " //
			+ "enabled_at TIMESTAMP NOT NULL DEFAULT now(), " //
			+ "PRIMARY KEY (username, extension))";

	/** Extension names as DuckDB lists them; also keeps them safe to put in a {@code LOAD} statement. */
	private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");

	/** The enabled extensions of a user, only when the user has the privilege (directly or through a role). */
	private static final String TO_LOAD = "SELECT e.extension FROM main.opencanard_user_extensions e "
			+ "WHERE e.username = ? AND (EXISTS (SELECT 1 FROM main.opencanard_user_privileges p "
			+ "WHERE p.username = e.username AND p.privilege = ?) OR EXISTS (SELECT 1 FROM main.opencanard_role_privileges rp "
			+ "JOIN main.opencanard_user_roles ur ON ur.role_name = rp.role_name "
			+ "WHERE ur.username = e.username AND rp.privilege = ?)) ORDER BY e.extension";

	private final Connection metadatadb;
	private final PrivilegeRepository privileges = new PrivilegeRepository();

	public UserExtensions(Connection metadatadb) throws SQLException {
		this.metadatadb = metadatadb;
		try (Connection c = duplicate(); Statement st = c.createStatement()) {
			st.execute(CREATE_TABLE);
		}
	}

	/** True when the login has {@link Privileges#LOAD_EXTENSIONS}, directly or through a role. */
	public boolean allowed(String login) throws SQLException {
		try (Connection c = duplicate()) {
			return privileges.has(c, login, Privileges.LOAD_EXTENSIONS);
		}
	}

	/** The extensions the login enabled, whether or not it still has the privilege. */
	public Set<String> enabled(String login) throws SQLException {
		Set<String> out = new LinkedHashSet<>();
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement(
						"SELECT extension FROM main.opencanard_user_extensions WHERE username = ? ORDER BY extension")) {
			ps.setString(1, login);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					out.add(rs.getString(1));
				}
			}
		}
		return out;
	}

	/**
	 * Loads, in the database behind {@code conn}, the extensions the login enabled, if it has the privilege. An
	 * extension that cannot be loaded (for example because an admin uninstalled it) is logged and skipped: the
	 * connection is still good for everything else.
	 */
	public void loadInto(Connection conn, String login) throws SQLException {
		List<String> names = new ArrayList<>();
		try (Connection c = duplicate(); PreparedStatement ps = c.prepareStatement(TO_LOAD)) {
			ps.setString(1, login);
			ps.setString(2, Privileges.LOAD_EXTENSIONS);
			ps.setString(3, Privileges.LOAD_EXTENSIONS);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					names.add(rs.getString(1));
				}
			}
		}
		if (names.isEmpty()) {
			return;
		}
		try (Statement st = conn.createStatement()) {
			for (String name : names) {
				if (!NAME.matcher(name).matches()) {
					continue;
				}
				try {
					st.execute("LOAD " + name);
				} catch (SQLException e) {
					logger.warn("[extensions] cannot load {} for '{}': {}", name, login, e.getMessage());
				}
			}
		}
	}

	/**
	 * The extensions the user can choose from, as seen in its own database ({@code userConn}): every installed or
	 * built-in extension, with {@code name, description, version, builtIn, loaded, enabled}.
	 */
	public List<Map<String, Object>> list(Connection userConn, String login) throws SQLException {
		Set<String> enabled = enabled(login);
		List<Map<String, Object>> out = new ArrayList<>();
		try (Statement st = userConn.createStatement();
				ResultSet rs = st.executeQuery("SELECT extension_name, description, extension_version, install_mode, "
						+ "installed, loaded FROM duckdb_extensions() WHERE installed ORDER BY extension_name")) {
			while (rs.next()) {
				String name = rs.getString(1);
				boolean builtIn = "STATICALLY_LINKED".equalsIgnoreCase(rs.getString(4));
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("name", name);
				m.put("description", rs.getString(2));
				m.put("version", rs.getString(3));
				m.put("builtIn", builtIn);
				m.put("loaded", rs.getBoolean(6));
				m.put("enabled", builtIn || enabled.contains(name));
				out.add(m);
			}
		}
		return out;
	}

	/**
	 * Enables an extension for the login and loads it in its database now ({@code userConn}).
	 *
	 * @throws NotFoundException   no installed extension has that name
	 * @throws NotAllowedException a built-in extension (always loaded)
	 * @throws SQLException        DuckDB could not load it
	 */
	public void enable(Connection userConn, String login, String name)
			throws SQLException, NotFoundException, NotAllowedException {
		Map<String, Object> ext = find(userConn, login, name);
		if (Boolean.TRUE.equals(ext.get("builtIn"))) {
			throw new NotAllowedException("'" + name + "' is built into DuckDB and always loaded");
		}
		try (Statement st = userConn.createStatement()) {
			st.execute("LOAD " + name); // first, so an extension that cannot load is not stored
		}
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement("INSERT INTO main.opencanard_user_extensions(username, "
						+ "extension, enabled_at) VALUES (?, ?, now()) ON CONFLICT DO NOTHING")) {
			ps.setString(1, login);
			ps.setString(2, name);
			ps.executeUpdate();
		}
		logger.info("[extensions] '{}' enabled {}", login, name);
	}

	/**
	 * Disables an extension for the login. It is no longer loaded from the next time the database is opened; DuckDB
	 * keeps it loaded until then.
	 */
	public void disable(String login, String name) throws SQLException, NotFoundException {
		checkName(name);
		try (Connection c = duplicate();
				PreparedStatement ps = c.prepareStatement(
						"DELETE FROM main.opencanard_user_extensions WHERE username = ? AND extension = ?")) {
			ps.setString(1, login);
			ps.setString(2, name);
			ps.executeUpdate();
		}
		logger.info("[extensions] '{}' disabled {}", login, name);
	}

	/** One extension of {@link #list}. */
	public Map<String, Object> find(Connection userConn, String login, String name)
			throws SQLException, NotFoundException {
		checkName(name);
		for (Map<String, Object> e : list(userConn, login)) {
			if (name.equals(e.get("name"))) {
				return e;
			}
		}
		throw new NotFoundException("No installed extension is named '" + name
				+ "'. An admin installs extensions in Administration › Extensions.");
	}

	/** Removes the choices of a user being deleted, inside the caller's transaction. */
	public static void deleteByUser(Connection db, String username) throws SQLException {
		try (PreparedStatement ps = db.prepareStatement("DELETE FROM main.opencanard_user_extensions WHERE username = ?")) {
			ps.setString(1, username);
			ps.executeUpdate();
		}
	}

	private static void checkName(String name) throws NotFoundException {
		if (name == null || !NAME.matcher(name).matches()) {
			throw new NotFoundException("No installed extension is named '" + name + "'");
		}
	}

	private Connection duplicate() throws SQLException {
		return ((DuckDBConnection) metadatadb).duplicate();
	}
}
