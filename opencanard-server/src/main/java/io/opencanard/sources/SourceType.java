package io.opencanard.sources;

/**
 * The kinds of external source a user can attach to its database, besides S3 storages (#39). Each one needs a DuckDB
 * extension that an admin installed (Administration &gt; Extensions); the server loads it for the source.
 */
public enum SourceType {

	MYSQL("MySQL", "mysql_scanner", "mysql", 3306),
	POSTGRES("PostgreSQL", "postgres_scanner", "postgres", 5432),
	SQLITE("SQLite", "sqlite_scanner", "sqlite", 0),
	DELTA("Delta Lake", "delta", "delta", 0);

	/** Shown in the console. */
	public final String label;
	/** The DuckDB extension it needs, as {@code duckdb_extensions()} names it. */
	public final String extension;
	/** The {@code TYPE} of {@code ATTACH} and {@code CREATE SECRET}. */
	public final String duckdbType;
	/** The default port of a network source; 0 for a file. */
	public final int defaultPort;

	SourceType(String label, String extension, String duckdbType, int defaultPort) {
		this.label = label;
		this.extension = extension;
		this.duckdbType = duckdbType;
		this.defaultPort = defaultPort;
	}

	/** A server (host, port, database, user, password) rather than a file or a path. */
	public boolean isNetwork() {
		return defaultPort > 0;
	}

	/** The type for a name such as {@code mysql} or {@code POSTGRES}; null when unknown. */
	public static SourceType parse(String name) {
		if (name == null) {
			return null;
		}
		for (SourceType t : values()) {
			if (t.name().equalsIgnoreCase(name.trim()) || t.duckdbType.equalsIgnoreCase(name.trim())) {
				return t;
			}
		}
		return null;
	}
}
