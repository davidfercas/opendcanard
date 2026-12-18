package io.opencanard.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetadataSchemaTest {

	@TempDir
	Path dir;

	/** The tables of OpenCanard 0.1.0, exactly as that release created them, with some content. */
	private static final String[] V0_1_0 = {
			"CREATE TABLE opencanard_users(username VARCHAR PRIMARY KEY, password_hash VARCHAR NOT NULL, "
					+ "created_at TIMESTAMP NOT NULL DEFAULT now())",
			"CREATE TABLE opencanard_roles(name VARCHAR PRIMARY KEY, description VARCHAR NOT NULL DEFAULT '')",
			"CREATE TABLE opencanard_user_roles(username VARCHAR NOT NULL, role_name VARCHAR NOT NULL, "
					+ "PRIMARY KEY (username, role_name))",
			"CREATE TABLE opencanard_user_privileges(username VARCHAR NOT NULL, privilege VARCHAR NOT NULL, "
					+ "PRIMARY KEY (username, privilege))",
			"CREATE TABLE opencanard_role_privileges(role_name VARCHAR NOT NULL, privilege VARCHAR NOT NULL, "
					+ "PRIMARY KEY (role_name, privilege))",
			"CREATE TABLE opencanard_databases(login VARCHAR NOT NULL, database_name VARCHAR NOT NULL, "
					+ "duckdb_file VARCHAR NOT NULL, created_at TIMESTAMP NOT NULL DEFAULT now(), "
					+ "PRIMARY KEY (login, database_name))",
			"CREATE TABLE opencanard_storages(login VARCHAR NOT NULL, name VARCHAR NOT NULL, bucket VARCHAR NOT NULL, "
					+ "region VARCHAR NOT NULL, endpoint VARCHAR, url_style VARCHAR NOT NULL DEFAULT 'vhost', "
					+ "use_ssl BOOLEAN NOT NULL DEFAULT true, path_prefix VARCHAR NOT NULL DEFAULT '', "
					+ "access_key_id VARCHAR NOT NULL, secret_access_key_enc VARCHAR NOT NULL, "
					+ "created_at TIMESTAMP NOT NULL DEFAULT now(), updated_at TIMESTAMP NOT NULL DEFAULT now(), "
					+ "PRIMARY KEY (login, name))",
			"CREATE TABLE IF NOT EXISTS opencanard_settings(name VARCHAR PRIMARY KEY, value VARCHAR NOT NULL, "
					+ "updated_at TIMESTAMP NOT NULL DEFAULT now(), updated_by VARCHAR)",
			"CREATE TABLE IF NOT EXISTS opencanard_user_extensions(username VARCHAR NOT NULL, "
					+ "extension VARCHAR NOT NULL, enabled_at TIMESTAMP NOT NULL DEFAULT now(), "
					+ "PRIMARY KEY (username, extension))",
			"INSERT INTO opencanard_users(username, password_hash) VALUES ('admin', '$2a$10$admin'), "
					+ "('alice', '$2a$10$alice')",
			"INSERT INTO opencanard_roles VALUES ('admin', 'Administrators'), ('user', 'Regular users'), "
					+ "('analyst', 'Custom role')",
			"INSERT INTO opencanard_user_roles VALUES ('admin', 'admin'), ('alice', 'analyst')",
			"INSERT INTO opencanard_user_privileges VALUES ('alice', 'READ_ONLY')",
			"INSERT INTO opencanard_databases(login, database_name, duckdb_file) VALUES ('alice', 'alice', "
					+ "'users/alice.duckdb')",
			"INSERT INTO opencanard_storages(login, name, bucket, region, access_key_id, secret_access_key_enc) "
					+ "VALUES ('alice', 's3', 'bucket', 'eu-west-1', 'AKIA', 'enc')",
			"INSERT INTO opencanard_settings(name, value) VALUES ('memory_limit', '4GB')" };

	@Test
	void upgradesAnOpenCanard010Database() throws Exception {
		Path db = dir.resolve("metadata.duckdb");
		run(db, V0_1_0);

		MetadataSchema.Result result = MetadataSchema.upgrade(db, dir.resolve("backups"), "test");

		assertEquals(0, result.fromVersion());
		assertEquals(MetadataSchema.latestVersion(), result.toVersion());
		assertTrue(result.upgraded());
		try (Connection c = open(db)) {
			assertEquals(MetadataSchema.latestVersion(), MetadataSchema.currentVersion(c));
			assertEquals(versionsUpTo(MetadataSchema.latestVersion()),
					strings(c, "SELECT version FROM opencanard_schema_version ORDER BY version"));
			// the content is kept
			assertEquals(List.of("admin|$2a$10$admin", "alice|$2a$10$alice"),
					strings(c, "SELECT username || '|' || password_hash FROM opencanard_users ORDER BY 1"));
			assertEquals(List.of("admin|admin", "alice|analyst"),
					strings(c, "SELECT username || '|' || role_name FROM opencanard_user_roles ORDER BY 1"));
			assertEquals(List.of("admin|Administrators", "analyst|Custom role", "user|Regular users"),
					strings(c, "SELECT name || '|' || description FROM opencanard_roles ORDER BY 1"));
			assertEquals(List.of("alice|READ_ONLY"),
					strings(c, "SELECT username || '|' || privilege FROM opencanard_user_privileges"));
			assertEquals(List.of("users/alice.duckdb"), strings(c, "SELECT duckdb_file FROM opencanard_databases"));
			assertEquals(List.of("enc"), strings(c, "SELECT secret_access_key_enc FROM opencanard_storages"));
			assertEquals(List.of("4GB"), strings(c, "SELECT value FROM opencanard_settings"));
			// what was added after 0.1.0
			assertTrue(MetadataSchema.columnExists(c, "opencanard_users", "password_changed_ms"));
			assertTrue(MetadataSchema.tableExists(c, "opencanard_sources"));
			assertTrue(MetadataSchema.tableExists(c, "opencanard_table_history"));
			assertEquals(2, strings(c, "SELECT username FROM opencanard_users WHERE password_changed_ms IS NULL").size());
		}

		// the copy is the 0.1.0 database, untouched
		Path backup = result.backup();
		assertNotNull(backup);
		assertTrue(Files.isRegularFile(backup));
		assertTrue(backup.getFileName().toString().startsWith("metadata-schema-v0-"));
		try (Connection c = open(backup)) {
			assertEquals(0, MetadataSchema.currentVersion(c));
			assertFalse(MetadataSchema.columnExists(c, "opencanard_users", "password_changed_ms"));
			assertEquals(2, strings(c, "SELECT username FROM opencanard_users").size());
		}
	}

	@Test
	void secondStartChangesNothing() throws Exception {
		Path db = dir.resolve("metadata.duckdb");
		run(db, V0_1_0);
		MetadataSchema.upgrade(db, dir.resolve("backups"), "test");

		MetadataSchema.Result again = MetadataSchema.upgrade(db, dir.resolve("backups"), "test");

		assertFalse(again.upgraded());
		assertNull(again.backup());
		assertEquals(1, backups().size());
	}

	@Test
	void buildsANewDatabaseWithoutBackup() throws Exception {
		Path db = dir.resolve("metadata.duckdb");

		MetadataSchema.Result result = MetadataSchema.upgrade(db, dir.resolve("backups"), "test");

		assertEquals(0, result.fromVersion());
		assertEquals(MetadataSchema.latestVersion(), result.toVersion());
		assertNull(result.backup());
		assertTrue(backups().isEmpty());
		try (Connection c = open(db)) {
			assertEquals(List.of("admin", "user"), strings(c, "SELECT name FROM opencanard_roles ORDER BY 1"));
			assertTrue(MetadataSchema.columnExists(c, "opencanard_users", "password_changed_ms"));
			assertEquals(List.of("test"),
					strings(c, "SELECT DISTINCT server_version FROM opencanard_schema_version"));
		}
	}

	@Test
	void movesTheRoleColumnOfDevelopmentBuilds() throws Exception {
		Path db = dir.resolve("metadata.duckdb");
		run(db, "CREATE TABLE opencanard_users(username VARCHAR PRIMARY KEY, password_hash VARCHAR NOT NULL, "
				+ "role VARCHAR, created_at TIMESTAMP NOT NULL DEFAULT now())",
				"INSERT INTO opencanard_users(username, password_hash, role) VALUES ('admin', 'h', 'admin'), "
						+ "('bob', 'h', 'analyst'), ('carol', 'h', NULL)");

		MetadataSchema.upgrade(db, dir.resolve("backups"), "test");

		try (Connection c = open(db)) {
			assertFalse(MetadataSchema.columnExists(c, "opencanard_users", "role"));
			assertEquals(List.of("admin|admin", "bob|analyst"),
					strings(c, "SELECT username || '|' || role_name FROM opencanard_user_roles ORDER BY 1"));
			assertEquals(List.of("admin", "analyst", "user"), strings(c, "SELECT name FROM opencanard_roles ORDER BY 1"));
		}
	}

	@Test
	void refusesADatabaseOfANewerServer() throws Exception {
		Path db = dir.resolve("metadata.duckdb");
		MetadataSchema.upgrade(db, dir.resolve("backups"), "test");
		int newer = MetadataSchema.latestVersion() + 1;
		run(db, "INSERT INTO opencanard_schema_version(version, description) VALUES (" + newer + ", 'from the future')");

		MetadataSchema.NewerSchemaException e = assertThrows(MetadataSchema.NewerSchemaException.class,
				() -> MetadataSchema.upgrade(db, dir.resolve("backups"), "test"));

		assertEquals(newer, e.databaseVersion());
		assertTrue(e.getMessage().contains("docs/operations.md"), e.getMessage());
		assertTrue(backups().isEmpty());
		try (Connection c = open(db)) {
			assertEquals(newer, MetadataSchema.currentVersion(c));
		}
	}

	@Test
	void aFailedMigrationIsRolledBackAndTheBackupIsNamed() throws Exception {
		Path db = dir.resolve("metadata.duckdb");
		run(db, V0_1_0);
		List<MetadataSchema.Migration> migrations = new ArrayList<>(MetadataSchema.MIGRATIONS);
		int failing = MetadataSchema.latestVersion() + 1;
		migrations.add(new MetadataSchema.Migration(failing, "fails half way", conn -> {
			try (Statement st = conn.createStatement()) {
				st.execute("CREATE TABLE half_done(x INTEGER)");
				st.execute("ALTER TABLE opencanard_users ADD COLUMN half_done INTEGER");
				st.execute("SELECT * FROM no_such_table");
			}
		}));

		SQLException e = assertThrows(SQLException.class,
				() -> MetadataSchema.upgrade(db, dir.resolve("backups"), "test", migrations));

		assertTrue(e.getMessage().contains("Migration " + failing), e.getMessage());
		assertTrue(e.getMessage().contains("schema version " + MetadataSchema.latestVersion()), e.getMessage());
		assertEquals(1, backups().size());
		assertTrue(e.getMessage().contains(backups().get(0).toString()), e.getMessage());
		try (Connection c = open(db)) {
			// the migrations before it were kept, nothing of the failed one is left
			assertEquals(MetadataSchema.latestVersion(), MetadataSchema.currentVersion(c));
			assertFalse(MetadataSchema.tableExists(c, "half_done"));
			assertFalse(MetadataSchema.columnExists(c, "opencanard_users", "half_done"));
		}
	}

	// ----- helpers -----

	private static Connection open(Path db) throws SQLException {
		return DriverManager.getConnection(MetadataSchema.jdbcUrl(db));
	}

	private static void run(Path db, String... sql) throws SQLException {
		try (Connection c = open(db); Statement st = c.createStatement()) {
			for (String s : sql) {
				st.execute(s);
			}
		}
	}

	private static List<String> strings(Connection c, String sql) throws SQLException {
		List<String> out = new ArrayList<>();
		try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
			while (rs.next()) {
				out.add(rs.getString(1));
			}
		}
		return out;
	}

	private static List<String> versionsUpTo(int latest) {
		List<String> out = new ArrayList<>();
		for (int v = 1; v <= latest; v++) {
			out.add(String.valueOf(v));
		}
		return out;
	}

	private List<Path> backups() throws Exception {
		Path b = dir.resolve("backups");
		if (!Files.isDirectory(b)) {
			return List.of();
		}
		try (Stream<Path> s = Files.list(b)) {
			return s.filter(p -> p.getFileName().toString().endsWith(".duckdb")).sorted().toList();
		}
	}
}
