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
 * extensions, from the ones an admin installed. The choice is stored in {@code opencanard_user_extensions}.
 * {@link UserConnections} passes {@link #toLoad} to {@link UserDatabases#connect}, which loads them when it opens the
 * database, before the sandbox locks it (afterwards DuckDB refuses {@code LOAD}). When the list changes (an extension
 * enabled or disabled, the privilege granted or revoked) the database is opened again on the user's next connection,
 * once its running queries have finished, so the change also unloads extensions.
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
	private final UserDatabases userDatabases;
	private final PrivilegeRepository privileges = new PrivilegeRepository();

	public UserExtensions(Connection metadatadb, UserDatabases userDatabases) throws SQLException {
		this.metadatadb = metadatadb;
		this.userDatabases = userDatabases;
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
	 * The extensions to load in the login's database: the ones it enabled, if it has the privilege (directly or
	 * through a role); none otherwise. {@link UserDatabases} loads them when it opens the database, before the
	 * sandbox locks it, and opens the database again when this list changes.
	 */
	public List<String> toLoad(String login) throws SQLException {
		List<String> names = new ArrayList<>();
		try (Connection c = duplicate(); PreparedStatement ps = c.prepareStatement(TO_LOAD)) {
			ps.setString(1, login);
			ps.setString(2, Privileges.LOAD_EXTENSIONS);
			ps.setString(3, Privileges.LOAD_EXTENSIONS);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					String name = rs.getString(1);
					if (NAME.matcher(name).matches()) {
						names.add(name);
					}
				}
			}
		}
		return names;
	}

	/**
	 * Every extension DuckDB knows, with whether it is installed on the server: {@code name -> installed}. Read on the
	 * metadata database, which is not sandboxed: a user's locked database cannot run {@code duckdb_extensions()}.
	 * Installed extensions are shared by every database of the server.
	 */
	public Map<String, Boolean> installed() throws SQLException {
		Map<String, Boolean> out = new LinkedHashMap<>();
		try (Connection c = duplicate();
				Statement st = c.createStatement();
				ResultSet rs = st.executeQuery("SELECT extension_name, installed FROM duckdb_extensions()")) {
			while (rs.next()) {
				out.put(rs.getString(1), rs.getBoolean(2));
			}
		}
		return out;
	}

	/**
	 * The extensions the user can choose from: every installed or built-in extension, with {@code name, description,
	 * version, builtIn, loaded, enabled}. Installed ones come from the metadata database, {@code loaded} from what was
	 * loaded when the user's database was opened ({@link UserDatabases#loadedExtensions}).
	 */
	public List<Map<String, Object>> list(String login) throws SQLException {
		Set<String> enabled = enabled(login);
		Set<String> loaded = userDatabases.loadedExtensions(login);
		List<Map<String, Object>> out = new ArrayList<>();
		try (Connection c = duplicate();
				Statement st = c.createStatement();
				ResultSet rs = st.executeQuery("SELECT extension_name, description, extension_version, install_mode "
						+ "FROM duckdb_extensions() WHERE installed ORDER BY extension_name")) {
			while (rs.next()) {
				String name = rs.getString(1);
				boolean builtIn = "STATICALLY_LINKED".equalsIgnoreCase(rs.getString(4));
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("name", name);
				m.put("description", rs.getString(2));
				m.put("version", rs.getString(3));
				m.put("builtIn", builtIn);
				m.put("loaded", builtIn || loaded.contains(name));
				m.put("enabled", builtIn || enabled.contains(name));
				out.add(m);
			}
		}
		return out;
	}

	/**
	 * Enables an extension for the login. It is loaded when the user's database is next opened, which its next
	 * connection does (the list of extensions changed).
	 *
	 * @throws NotFoundException   no installed extension has that name
	 * @throws NotAllowedException a built-in extension (always loaded)
	 */
	public void enable(String login, String name) throws SQLException, NotFoundException, NotAllowedException {
		Map<String, Object> ext = find(login, name);
		if (Boolean.TRUE.equals(ext.get("builtIn"))) {
			throw new NotAllowedException("'" + name + "' is built into DuckDB and always loaded");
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
	 * Disables an extension for the login. The user's next connection opens its database again without it (DuckDB
	 * cannot unload an extension from an open database).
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
	public Map<String, Object> find(String login, String name) throws SQLException, NotFoundException {
		checkName(name);
		for (Map<String, Object> e : list(login)) {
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
