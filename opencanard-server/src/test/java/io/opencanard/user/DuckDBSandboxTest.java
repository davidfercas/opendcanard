package io.opencanard.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The DuckDB sandbox of user databases (#24, #25): user SQL cannot read the server's files (such as
 * {@code metadata/jwt.key}), attach other databases, write files or undo the lock.
 */
class DuckDBSandboxTest {

	private static String quoted(Path p) {
		// forward slashes, as DuckDBSandbox writes them in allowed_directories (DuckDB accepts them on Windows too)
		return "'" + p.toAbsolutePath().toString().replace('\\', '/').replace("'", "''") + "'";
	}

	@Test
	void userSqlCannotReachTheServersFiles(@TempDir Path dir) throws Exception {
		Path key = dir.resolve("jwt.key");
		Files.writeString(key, "top-secret-signing-key");
		Path other = dir.resolve("other.duckdb");
		try (Connection c = DriverManager.getConnection("jdbc:duckdb:" + dir.resolve("user.duckdb"))) {
			new DuckDBSandbox(List.of()).apply(c, List.of());
			try (Statement st = c.createStatement()) {
				// the user's own database still works
				st.execute("CREATE TABLE t AS SELECT 42 AS x");
				try (ResultSet rs = st.executeQuery("SELECT x FROM t")) {
					assertTrue(rs.next());
					assertEquals(42, rs.getInt(1));
				}
				for (String sql : List.of( //
						"SELECT content FROM read_blob(" + quoted(key) + ")", //
						"SELECT * FROM read_csv('/etc/passwd')", //
						"ATTACH " + quoted(other) + " AS o", //
						"COPY t TO " + quoted(dir.resolve("out.csv")), //
						"SET enable_external_access = true", //
						"SET lock_configuration = false", //
						"SET allowed_directories = ['/']", //
						"INSTALL httpfs")) {
					assertThrows(SQLException.class, () -> st.execute(sql), sql);
				}
			}
		}
		assertTrue(!Files.exists(dir.resolve("out.csv")), "nothing was written");
	}

	@Test
	void theConfiguredDirectoriesAreReachable(@TempDir Path dir) throws Exception {
		Path shared = Files.createDirectories(dir.resolve("shared"));
		Files.writeString(shared.resolve("data.csv"), "a,b\n1,2\n");
		DuckDBSandbox sandbox = new DuckDBSandbox(List.of(shared.toString()));
		List<String> allowed = sandbox.allowedDirectories(List.of());
		assertEquals(List.of(shared.toString().replace('\\', '/') + "/"), allowed);
		try (Connection c = DriverManager.getConnection("jdbc:duckdb:" + dir.resolve("user.duckdb"))) {
			sandbox.apply(c, allowed);
			try (Statement st = c.createStatement();
					ResultSet rs = st.executeQuery("SELECT b FROM read_csv(" + quoted(shared.resolve("data.csv")) + ")")) {
				assertTrue(rs.next());
				assertEquals(2, rs.getInt(1));
			}
		}
	}

	@Test
	void storageScopesEndWithASlash() {
		DuckDBSandbox sandbox = new DuckDBSandbox(List.of());
		assertEquals(List.of("s3://bucket/"), sandbox.allowedDirectories(List.of("s3://bucket")));
		assertTrue(DuckDBSandbox.needsHttpfs(List.of("s3://bucket/")));
	}
}
