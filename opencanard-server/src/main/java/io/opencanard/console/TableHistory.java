package io.opencanard.console;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Who created each table and view, and who changed it last and when (#43). DuckDB keeps none of this, so OpenCanard
 * records it in the metadata database for the statements that run through it (web console, Arrow Flight and Arrow
 * Flight SQL), using {@link TableChanges} to find the tables a statement touches:
 * <pre>
 * opencanard_table_history  owner, catalog_name, schema_name, table_name, created_by, created_at, modified_by,
 *                           modified_at, PRIMARY KEY (owner, catalog_name, schema_name, table_name)
 * </pre>
 * {@code owner} is the database the table lives in: the login of a user for its own database (and the external
 * sources attached to it), {@link #METADATA_OWNER} for the metadata database the admins share. Tables created before
 * this was added, or changed outside OpenCanard, have no row or no creator: the console shows them as not recorded.
 * <p>
 * Recording never makes a statement fail: an error is logged and the statement's result is kept.
 */
public class TableHistory {

	private static final Logger logger = LogManager.getLogger(TableHistory.class);

	/** Owner of the tables of the metadata database. '@' cannot be in a login, so no user can take this name. */
	public static final String METADATA_OWNER = "@metadata";

	public static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS opencanard_table_history(" //
			+ "owner VARCHAR NOT NULL, " //
			+ "catalog_name VARCHAR NOT NULL, " //
			+ "schema_name VARCHAR NOT NULL, " //
			+ "table_name VARCHAR NOT NULL, " //
			+ "created_by VARCHAR, " //
			+ "created_at TIMESTAMPTZ, " //
			+ "modified_by VARCHAR NOT NULL, " //
			+ "modified_at TIMESTAMPTZ NOT NULL, " //
			+ "PRIMARY KEY (owner, catalog_name, schema_name, table_name))";

	/** A new connection to the metadata database. */
	public interface MetadataConnections {
		Connection open() throws SQLException;
	}

	/** Where a table is: catalog, schema and name as DuckDB spells them. */
	record Location(String catalog, String schema, String table) {
	}

	private final MetadataConnections metadata;

	public TableHistory(MetadataConnections metadata) throws SQLException {
		this.metadata = metadata;
		try (Connection c = metadata.open(); Statement st = c.createStatement()) {
			st.execute(CREATE_TABLE);
		}
	}

	/** The owner key of the database a login works on: the admins share the metadata database. */
	public static String ownerOf(String login, boolean admin) {
		return admin ? METADATA_OWNER : login;
	}

	/** True when a statement of {@code sql} creates, changes, renames or drops a table or view. */
	public static boolean touchesTables(String sql) {
		if (sql == null) {
			return false;
		}
		try {
			for (String statement : SqlSplitter.split(sql)) {
				if (!TableChanges.of(statement).isEmpty()) {
					return true;
				}
			}
		} catch (RuntimeException e) {
			// not something we understand
		}
		return false;
	}

	/**
	 * Records what the statements of {@code sql} did to tables and views. Call it after they ran successfully, with
	 * the connection they ran on (to find which catalog and schema an unqualified name is in).
	 */
	public void record(Connection conn, String owner, String login, String sql) {
		if (sql == null || owner == null) {
			return;
		}
		List<String> statements;
		try {
			statements = SqlSplitter.split(sql);
		} catch (RuntimeException e) {
			return;
		}
		for (String statement : statements) {
			List<TableChanges.Change> changes = TableChanges.of(statement);
			if (changes.isEmpty()) {
				continue; // queries: no work at all
			}
			for (TableChanges.Change change : changes) {
				try {
					apply(conn, owner, login, change);
				} catch (Exception e) {
					logger.warn("[table-history] cannot record that '{}' {} {}: {}", login,
							change.kind().name().toLowerCase(), String.join(".", change.name()), e.getMessage());
				}
			}
		}
	}

	private void apply(Connection conn, String owner, String login, TableChanges.Change change) throws SQLException {
		String[] current = current(conn);
		switch (change.kind()) {
		case CREATED:
		case ENSURED: {
			Location at = resolve(conn, change.name(), current);
			if (at != null && !"temp".equalsIgnoreCase(at.catalog())) {
				boolean replace = change.kind() == TableChanges.Kind.CREATED;
				try (Connection m = metadata.open()) {
					if (replace) {
						delete(m, owner, List.of(at));
					}
					try (PreparedStatement ps = m.prepareStatement("INSERT INTO main.opencanard_table_history("
							+ "owner, catalog_name, schema_name, table_name, created_by, created_at, modified_by, modified_at) "
							+ "VALUES (?, ?, ?, ?, ?, now(), ?, now()) ON CONFLICT DO NOTHING")) {
						bind(ps, owner, at);
						ps.setString(5, login);
						ps.setString(6, login);
						ps.executeUpdate();
					}
				}
			}
			break;
		}
		case CHANGED: {
			Location at = resolve(conn, change.name(), current);
			if (at != null && !"temp".equalsIgnoreCase(at.catalog())) {
				try (Connection m = metadata.open()) {
					touch(m, owner, at, login);
				}
			}
			break;
		}
		case DROPPED:
			try (Connection m = metadata.open()) {
				delete(m, owner, candidates(change.name(), current));
			}
			break;
		case RENAMED: {
			List<String> newName = new ArrayList<>(change.name());
			newName.set(newName.size() - 1, change.newName());
			Location at = resolve(conn, newName, current);
			if (at == null || "temp".equalsIgnoreCase(at.catalog())) {
				break;
			}
			try (Connection m = metadata.open()) {
				m.setAutoCommit(false);
				try {
					Map<String, Object> old = find(m, owner, candidates(change.name(), current));
					delete(m, owner, candidates(change.name(), current));
					delete(m, owner, List.of(at));
					if (old != null && old.get("createdBy") != null) {
						try (PreparedStatement ps = m.prepareStatement("INSERT INTO main.opencanard_table_history("
								+ "owner, catalog_name, schema_name, table_name, created_by, created_at, modified_by, "
								+ "modified_at) VALUES (?, ?, ?, ?, ?, to_timestamp(? / 1000.0), ?, now())")) {
							bind(ps, owner, at);
							ps.setString(5, (String) old.get("createdBy"));
							ps.setLong(6, (Long) old.get("createdMs"));
							ps.setString(7, login);
							ps.executeUpdate();
						}
					} else {
						touch(m, owner, at, login);
					}
					m.commit();
				} catch (SQLException e) {
					m.rollback();
					throw e;
				} finally {
					m.setAutoCommit(true);
				}
			}
			break;
		}
		default:
			break;
		}
	}

	/** Marks a table as changed by {@code login} now, keeping its creator. */
	private static void touch(Connection m, String owner, Location at, String login) throws SQLException {
		try (PreparedStatement ps = m.prepareStatement("INSERT INTO main.opencanard_table_history(owner, catalog_name, "
				+ "schema_name, table_name, modified_by, modified_at) VALUES (?, ?, ?, ?, ?, now()) "
				+ "ON CONFLICT DO UPDATE SET modified_by = excluded.modified_by, modified_at = excluded.modified_at")) {
			bind(ps, owner, at);
			ps.setString(5, login);
			ps.executeUpdate();
		}
	}

	private static void bind(PreparedStatement ps, String owner, Location at) throws SQLException {
		ps.setString(1, owner);
		ps.setString(2, at.catalog());
		ps.setString(3, at.schema());
		ps.setString(4, at.table());
	}

	/** Rows matching any candidate; a candidate with a null schema matches every schema of its catalog. */
	private static String where(List<Location> candidates) {
		StringBuilder b = new StringBuilder(" WHERE owner = ? AND (");
		for (int k = 0; k < candidates.size(); k++) {
			if (k > 0) {
				b.append(" OR ");
			}
			b.append("(lower(catalog_name) = lower(?) AND lower(table_name) = lower(?)");
			if (candidates.get(k).schema() != null) {
				b.append(" AND lower(schema_name) = lower(?)");
			}
			b.append(')');
		}
		return b.append(')').toString();
	}

	private static int bindWhere(PreparedStatement ps, String owner, List<Location> candidates) throws SQLException {
		int p = 1;
		ps.setString(p++, owner);
		for (Location c : candidates) {
			ps.setString(p++, c.catalog());
			ps.setString(p++, c.table());
			if (c.schema() != null) {
				ps.setString(p++, c.schema());
			}
		}
		return p;
	}

	private static void delete(Connection m, String owner, List<Location> candidates) throws SQLException {
		if (candidates.isEmpty()) {
			return;
		}
		try (PreparedStatement ps = m.prepareStatement("DELETE FROM main.opencanard_table_history" + where(candidates))) {
			bindWhere(ps, owner, candidates);
			ps.executeUpdate();
		}
	}

	private static Map<String, Object> find(Connection m, String owner, List<Location> candidates) throws SQLException {
		if (candidates.isEmpty()) {
			return null;
		}
		try (PreparedStatement ps = m.prepareStatement("SELECT created_by, epoch_ms(created_at), modified_by, "
				+ "epoch_ms(modified_at) FROM main.opencanard_table_history" + where(candidates) + " LIMIT 1")) {
			bindWhere(ps, owner, candidates);
			try (ResultSet rs = ps.executeQuery()) {
				if (!rs.next()) {
					return null;
				}
				Map<String, Object> out = new LinkedHashMap<>();
				out.put("createdBy", rs.getString(1));
				long created = rs.getLong(2);
				out.put("createdMs", rs.wasNull() ? null : created);
				out.put("modifiedBy", rs.getString(3));
				out.put("modifiedMs", rs.getLong(4));
				return out;
			}
		}
	}

	/**
	 * What was recorded for a table: {@code createdBy}, {@code createdAt}, {@code modifiedBy}, {@code modifiedAt}
	 * (ISO-8601 instants), each null when not recorded.
	 */
	public Map<String, Object> get(String owner, String catalog, String schema, String table) throws SQLException {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("createdBy", null);
		out.put("createdAt", null);
		out.put("modifiedBy", null);
		out.put("modifiedAt", null);
		try (Connection m = metadata.open()) {
			Map<String, Object> row = find(m, owner, List.of(new Location(catalog, schema, table)));
			if (row != null) {
				out.put("createdBy", row.get("createdBy"));
				out.put("createdAt", row.get("createdMs") == null ? null : Instant.ofEpochMilli((Long) row.get("createdMs")).toString());
				out.put("modifiedBy", row.get("modifiedBy"));
				out.put("modifiedAt", Instant.ofEpochMilli((Long) row.get("modifiedMs")).toString());
			}
		}
		return out;
	}

	/** Forgets the tables of a user being deleted, inside the caller's transaction. */
	public static void deleteByOwner(Connection db, String owner) throws SQLException {
		try (PreparedStatement ps = db.prepareStatement("DELETE FROM main.opencanard_table_history WHERE owner = ?")) {
			ps.setString(1, owner);
			ps.executeUpdate();
		}
	}

	// ---------- finding the table a name points to ----------

	/** current_database() and current_schema() of the connection the statement ran on. */
	private static String[] current(Connection conn) throws SQLException {
		try (Statement st = conn.createStatement();
				ResultSet rs = st.executeQuery("SELECT current_database(), current_schema()")) {
			rs.next();
			return new String[] { rs.getString(1), rs.getString(2) };
		}
	}

	/**
	 * Where a name can point, in DuckDB's order: {@code t} in the current schema; {@code x.t} in the schema x of the
	 * current catalog, else in the catalog x (any schema: its default one); {@code c.s.t} exactly.
	 */
	static List<Location> candidates(List<String> name, String[] current) {
		String table = name.get(name.size() - 1);
		List<Location> out = new ArrayList<>();
		if (name.size() == 1) {
			out.add(new Location(current[0], current[1], table));
		} else if (name.size() == 2) {
			out.add(new Location(current[0], name.get(0), table));
			out.add(new Location(name.get(0), null, table));
		} else {
			out.add(new Location(name.get(0), name.get(1), table));
		}
		return out;
	}

	/** The table or view a name points to, spelled as DuckDB keeps it; null when there is none. */
	private static Location resolve(Connection conn, List<String> name, String[] current) throws SQLException {
		for (Location c : candidates(name, current)) {
			String sql = "SELECT database_name, schema_name, name FROM ("
					+ "SELECT database_name, schema_name, table_name AS name FROM duckdb_tables() "
					+ "UNION ALL SELECT database_name, schema_name, view_name FROM duckdb_views() WHERE NOT internal) "
					+ "WHERE lower(database_name) = lower(?) AND lower(name) = lower(?)"
					+ (c.schema() != null ? " AND lower(schema_name) = lower(?)" : "")
					+ " ORDER BY schema_name NOT IN ('main', 'public'), schema_name LIMIT 1";
			try (PreparedStatement ps = conn.prepareStatement(sql)) {
				ps.setString(1, c.catalog());
				ps.setString(2, c.table());
				if (c.schema() != null) {
					ps.setString(3, c.schema());
				}
				try (ResultSet rs = ps.executeQuery()) {
					if (rs.next()) {
						return new Location(rs.getString(1), rs.getString(2), rs.getString(3));
					}
				}
			}
		}
		return null;
	}
}
