package io.opencanard.extensions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

import io.opencanard.user.NotAllowedException;
import io.opencanard.user.NotFoundException;

/**
 * The DuckDB extensions of the server, behind the console's Administration &gt; Extensions (#36).
 * <p>
 * The list is {@code duckdb_extensions()} of the metadata database. "Installed" means the extension file is in DuckDB's
 * extension directory ({@code ~/.duckdb/extensions} unless {@code extension_directory} says otherwise): it is shared
 * by every database the server opens. "Loaded" is per database; the list shows the metadata database, which admins
 * query.
 * <ul>
 * <li>{@link #install} runs {@code INSTALL <name>}, which downloads the extension from DuckDB's repository;</li>
 * <li>{@link #uninstall} removes the extension file: DuckDB has no {@code UNINSTALL}. Only a file inside the extension
 * directory, named after the extension, is removed. Built-in (statically linked) extensions cannot be removed. A
 * database that has the extension loaded keeps it in memory until it is closed.</li>
 * </ul>
 */
public class ExtensionService {

	private static final Logger logger = LogManager.getLogger(ExtensionService.class);

	/** Extension names as DuckDB lists them; also keeps them safe to put in an {@code INSTALL} statement. */
	private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");

	private static final String LIST = "SELECT extension_name, installed, loaded, extension_version, install_path, "
			+ "install_mode, installed_from, description FROM duckdb_extensions() ORDER BY extension_name";

	private final Connection metadatadb;

	public ExtensionService(Connection metadatadb) {
		this.metadatadb = metadatadb;
	}

	/**
	 * Every extension DuckDB knows: {@code name, installed, loaded, version, installPath, installMode, installedFrom,
	 * description, builtIn, removable}.
	 */
	public List<Map<String, Object>> list() throws SQLException {
		List<Map<String, Object>> out = new ArrayList<>();
		try (Connection c = duplicate(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(LIST)) {
			while (rs.next()) {
				out.add(row(rs));
			}
		}
		return out;
	}

	/** One extension as {@link #list} describes it. */
	public Map<String, Object> get(String name) throws SQLException, NotFoundException {
		checkName(name);
		for (Map<String, Object> e : list()) {
			if (name.equals(e.get("name"))) {
				return e;
			}
		}
		throw new NotFoundException("DuckDB has no extension named '" + name + "'");
	}

	/**
	 * Installs the extension (downloads it from DuckDB's repository). Installing one that is already installed does
	 * nothing.
	 *
	 * @throws SQLException when DuckDB cannot install it, for example without access to extensions.duckdb.org
	 */
	public Map<String, Object> install(String name, String by) throws SQLException, NotFoundException {
		Map<String, Object> e = get(name);
		if (Boolean.TRUE.equals(e.get("installed"))) {
			return e;
		}
		try (Connection c = duplicate(); Statement st = c.createStatement()) {
			st.execute("INSTALL " + name);
		}
		logger.info("[extensions] '{}' installed the extension {}", by, name);
		return get(name);
	}

	/**
	 * Loads an installed extension in the metadata database, which admins query (it is not sandboxed). DuckDB cannot
	 * unload it; it stays loaded until the server restarts. Users load extensions in their own database through the
	 * privilege LOAD_EXTENSIONS instead.
	 *
	 * @throws NotAllowedException the extension is not installed
	 * @throws SQLException        DuckDB could not load it
	 */
	public Map<String, Object> load(String name, String by) throws SQLException, NotFoundException, NotAllowedException {
		Map<String, Object> e = get(name);
		if (!Boolean.TRUE.equals(e.get("installed"))) {
			throw new NotAllowedException("'" + name + "' is not installed: install it first");
		}
		if (Boolean.TRUE.equals(e.get("loaded"))) {
			return e;
		}
		try (Connection c = duplicate(); Statement st = c.createStatement()) {
			st.execute("LOAD " + name);
		}
		logger.info("[extensions] '{}' loaded the extension {} in the metadata database", by, name);
		return get(name);
	}

	/**
	 * Removes an installed extension file. Uninstalling one that is not installed does nothing.
	 *
	 * @throws NotAllowedException for a built-in extension, or a file outside the extension directory
	 */
	public Map<String, Object> uninstall(String name, String by)
			throws SQLException, NotFoundException, NotAllowedException, IOException {
		Map<String, Object> e = get(name);
		if (Boolean.TRUE.equals(e.get("builtIn"))) {
			throw new NotAllowedException("'" + name + "' is built into DuckDB and cannot be uninstalled");
		}
		if (!Boolean.TRUE.equals(e.get("installed"))) {
			return e;
		}
		Path file = removableFile(name, (String) e.get("installPath"));
		Files.delete(file);
		// DuckDB writes the origin of the file next to it
		Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".info"));
		logger.info("[extensions] '{}' uninstalled the extension {} ({})", by, name, file);
		return get(name);
	}

	/**
	 * The file to remove for the extension: it must be named {@code <name>.duckdb_extension} and lie inside DuckDB's
	 * extension directory, so a crafted path never deletes anything else.
	 */
	Path removableFile(String name, String installPath) throws SQLException, NotAllowedException, IOException {
		if (installPath == null || installPath.isBlank()) {
			throw new NotAllowedException("DuckDB does not say where '" + name + "' is installed");
		}
		Path file;
		Path root;
		try {
			file = Paths.get(installPath).toAbsolutePath().normalize();
			root = extensionDirectory();
		} catch (InvalidPathException ex) {
			throw new NotAllowedException("'" + name + "' has an unusable install path: " + installPath);
		}
		if (!file.getFileName().toString().equals(name + ".duckdb_extension")) {
			throw new NotAllowedException("'" + name + "' is installed as " + file + ", which is not its own file");
		}
		Path realFile = file.toRealPath();
		Path realRoot = Files.exists(root) ? root.toRealPath() : root;
		if (!realFile.startsWith(realRoot) || !Files.isRegularFile(realFile)) {
			throw new NotAllowedException("'" + name + "' is installed outside DuckDB's extension directory (" + realRoot
					+ "); remove " + realFile + " by hand");
		}
		return realFile;
	}

	/** DuckDB's {@code extension_directory}, or its default {@code ~/.duckdb/extensions}. */
	private Path extensionDirectory() throws SQLException {
		String dir = null;
		try (Connection c = duplicate();
				Statement st = c.createStatement();
				ResultSet rs = st.executeQuery("SELECT current_setting('extension_directory')")) {
			if (rs.next()) {
				dir = rs.getString(1);
			}
		}
		if (dir == null || dir.isBlank()) {
			return Paths.get(System.getProperty("user.home"), ".duckdb", "extensions").toAbsolutePath().normalize();
		}
		return Paths.get(dir).toAbsolutePath().normalize();
	}

	private static Map<String, Object> row(ResultSet rs) throws SQLException {
		String mode = rs.getString("install_mode");
		boolean installed = rs.getBoolean("installed");
		boolean builtIn = "STATICALLY_LINKED".equalsIgnoreCase(mode);
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("name", rs.getString("extension_name"));
		m.put("installed", installed);
		m.put("loaded", rs.getBoolean("loaded"));
		m.put("version", rs.getString("extension_version"));
		m.put("installPath", rs.getString("install_path"));
		m.put("installMode", mode);
		m.put("installedFrom", rs.getString("installed_from"));
		m.put("description", rs.getString("description"));
		m.put("builtIn", builtIn);
		m.put("removable", installed && !builtIn);
		return m;
	}

	private static void checkName(String name) throws NotFoundException {
		if (name == null || !NAME.matcher(name).matches()) {
			throw new NotFoundException("DuckDB has no extension named '" + name + "'");
		}
	}

	private Connection duplicate() throws SQLException {
		return ((DuckDBConnection) metadatadb).duplicate();
	}
}
