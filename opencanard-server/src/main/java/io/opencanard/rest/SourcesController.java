package io.opencanard.rest;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.sources.Source;
import io.opencanard.sources.SourceService;
import io.opencanard.sources.SourceType;
import io.opencanard.user.UserConnections;

/**
 * The MySQL, PostgreSQL, SQLite and Delta sources of the console's External Sources panel ({@code /api/sources},
 * #39). S3 storages keep their own endpoints ({@code /api/storages}). Listing is open to every user; adding,
 * changing, removing and testing need {@link UserConnections#canManageSources} and are not for admins, who work on the
 * shared metadata database.
 * <p>
 * After a change the user's database is opened again with the new sources (they are attached before the sandbox locks
 * it). When running queries still hold it, the change is saved and applies once they finish: the answer then carries
 * {@code pending}.
 */
public class SourcesController {

	private static final Logger logger = LogManager.getLogger(SourcesController.class);

	private final UserConnections userConnections;

	public SourcesController(UserConnections userConnections) {
		this.userConnections = userConnections;
	}

	private interface Call {
		void run(String login) throws Exception;
	}

	@OpenApi(path = "/api/sources", methods = HttpMethod.GET, summary = "My external sources",
			description = "{canManage, types: [{type, label, extension, installed, network, defaultPort}], sources: [{name, "
					+ "type, typeLabel, extension, host, port, database, username, path, readOnly, hasPassword, status "
					+ "(attached, error, pending), error}]}. Passwords are never returned.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			responses = { @OpenApiResponse(status = "200", description = "The sources") })
	public void list(Context ctx) {
		handle(ctx, login -> {
			SourceService service = userConnections.sources();
			if (!userConnections.worksOnMetadata(login)) {
				// opening the database attaches the sources, so the status is current
				try {
					userConnections.open(login).close();
				} catch (SQLException e) {
					logger.debug("'{}' cannot open its database for the sources status: {}", login, e.getMessage());
				}
			}
			List<Map<String, Object>> sources = new ArrayList<>();
			for (Source s : service.list(login)) {
				sources.add(service.describe(s));
			}
			Map<String, Object> out = new LinkedHashMap<>();
			// admins work on the shared metadata database, where they ATTACH sources themselves
			out.put("canManage", !userConnections.worksOnMetadata(login) && userConnections.canManageSources(login));
			out.put("types", types(login));
			out.put("sources", sources);
			ctx.json(out);
		});
	}

	@OpenApi(path = "/api/sources/{name}/catalog", methods = HttpMethod.GET, summary = "Schemas and tables of a source",
			description = "The structure of one source, in the shape of /api/catalog (databases -> schemas -> tables). "
					+ "Columns come from /api/columns?catalog=<name>&schema=&table=. 409 when the source is not attached.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "{databases: [...]}"),
					@OpenApiResponse(status = "404", description = "No such source"),
					@OpenApiResponse(status = "409", description = "The source is not attached; the message says why") })
	public void catalog(Context ctx) {
		String name = ctx.pathParam("name");
		handle(ctx, login -> {
			SourceService service = userConnections.sources();
			Source source = service.get(login, name);
			try (Connection conn = userConnections.open(login)) {
				Map<String, Object> described = service.describe(source);
				if ("error".equals(described.get("status"))) {
					error(ctx, 409, String.valueOf(described.get("error")));
					return;
				}
				ctx.json(io.opencanard.console.CatalogReader.catalog(conn, null, name));
			}
		});
	}

	@OpenApi(path = "/api/sources", methods = HttpMethod.POST, summary = "Add an external source",
			description = "Body: {name, type (MYSQL, POSTGRES, SQLITE, DELTA), host, port, database, username, password, "
					+ "path, readOnly}. Needs LOAD_EXTENSIONS and not READ_ONLY.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			responses = { @OpenApiResponse(status = "201", description = "The source"),
					@OpenApiResponse(status = "400", description = "A field is invalid"),
					@OpenApiResponse(status = "403", description = "Not allowed to manage sources") })
	public void create(Context ctx) {
		Map<String, Object> body = body(ctx);
		manage(ctx, login -> {
			Source s = userConnections.sources().create(login, body);
			ctx.status(201);
			answer(ctx, login, s.name());
		});
	}

	@OpenApi(path = "/api/sources/{name}", methods = HttpMethod.PUT, summary = "Change an external source",
			description = "Same body as POST; the name and type stay. An empty password keeps the saved one; "
					+ "clearPassword: true removes it.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "The source"),
					@OpenApiResponse(status = "400", description = "A field is invalid"),
					@OpenApiResponse(status = "403", description = "Not allowed to manage sources"),
					@OpenApiResponse(status = "404", description = "No such source") })
	public void update(Context ctx) {
		Map<String, Object> body = body(ctx);
		String name = ctx.pathParam("name");
		manage(ctx, login -> {
			userConnections.sources().update(login, name, body);
			answer(ctx, login, name);
		});
	}

	@OpenApi(path = "/api/sources/{name}", methods = HttpMethod.DELETE, summary = "Remove an external source",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "{removed, pending?}"),
					@OpenApiResponse(status = "403", description = "Not allowed to manage sources"),
					@OpenApiResponse(status = "404", description = "No such source") })
	public void delete(Context ctx) {
		String name = ctx.pathParam("name");
		manage(ctx, login -> {
			userConnections.sources().delete(login, name);
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("removed", name);
			String pending = reopen(login);
			if (pending != null) {
				out.put("pending", pending);
			}
			ctx.json(out);
		});
	}

	@OpenApi(path = "/api/sources/test", methods = HttpMethod.POST, summary = "Test an external source",
			description = "Tries the source on a throwaway database without saving it: {ok, message}. With the name of a "
					+ "saved source and no password, its saved password is used.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			responses = { @OpenApiResponse(status = "200", description = "{ok, message}"),
					@OpenApiResponse(status = "403", description = "Not allowed to manage sources") })
	public void test(Context ctx) {
		Map<String, Object> body = body(ctx);
		manage(ctx, login -> {
			Map<String, Object> out = new LinkedHashMap<>();
			try {
				out.put("message", userConnections.sources().test(login, body));
				out.put("ok", true);
			} catch (SourceService.InvalidSourceException e) {
				out.put("message", e.getMessage());
				out.put("ok", false);
			}
			ctx.json(out);
		});
	}

	/** The types the user can add, with whether their extension is installed on the server. */
	private List<Map<String, Object>> types(String login) {
		// read on the metadata database: the user's sandboxed database cannot run duckdb_extensions()
		Map<String, Boolean> installed = new LinkedHashMap<>();
		try {
			installed = userConnections.extensions().installed();
		} catch (SQLException e) {
			logger.warn("Cannot list the installed extensions: {}", e.getMessage());
		}
		List<Map<String, Object>> out = new ArrayList<>();
		for (SourceType t : SourceType.values()) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("type", t.name());
			m.put("label", t.label);
			m.put("extension", t.extension);
			m.put("installed", installed.getOrDefault(t.extension, false));
			m.put("network", t.isNetwork());
			m.put("defaultPort", t.defaultPort);
			out.add(m);
		}
		return out;
	}

	/** Answers the source after reopening the database with it. */
	private void answer(Context ctx, String login, String name) throws Exception {
		String pending = reopen(login);
		SourceService service = userConnections.sources();
		Map<String, Object> out = new LinkedHashMap<>(service.describe(service.get(login, name)));
		if (pending != null) {
			out.put("pending", pending);
		}
		ctx.json(out);
	}

	/**
	 * Opens a connection, which reopens the database with the current sources. Null when that worked, otherwise a
	 * note for the user.
	 */
	private String reopen(String login) {
		if (userConnections.worksOnMetadata(login)) {
			return null;
		}
		try {
			userConnections.open(login).close();
			return null;
		} catch (SQLException e) {
			logger.info("'{}' changed its sources; the database reopens later: {}", login, e.getMessage());
			return "Saved. Your database is busy with running queries: the change applies when they finish.";
		}
	}

	private void manage(Context ctx, Call call) {
		String login = ctx.attribute("username");
		try {
			if (userConnections.worksOnMetadata(login)) {
				error(ctx, 403, "Admins work on the shared metadata database: attach sources there with ATTACH.");
				return;
			}
			if (!userConnections.canManageSources(login)) {
				error(ctx, 403, "Adding, changing or removing sources needs the privilege LOAD_EXTENSIONS and no "
						+ "READ_ONLY privilege. Ask an admin.");
				return;
			}
		} catch (Exception e) {
			logger.error("Cannot read the privileges of '{}'", login, e);
			error(ctx, 500, "Your privileges could not be read: " + e.getMessage());
			return;
		}
		handle(ctx, call);
	}

	private void handle(Context ctx, Call call) {
		String login = ctx.attribute("username");
		try {
			call.run(login);
		} catch (SourceService.InvalidSourceException e) {
			error(ctx, 400, e.getMessage());
		} catch (SourceService.SourceNotFoundException e) {
			error(ctx, 404, e.getMessage());
		} catch (Exception e) {
			logger.error("Sources request of '{}' failed", login, e);
			error(ctx, 500, "Unexpected error: " + e.getMessage());
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> body(Context ctx) {
		try {
			Map<String, Object> m = ctx.bodyAsClass(Map.class);
			return m == null ? Map.of() : m;
		} catch (Exception e) {
			return Map.of();
		}
	}

	private static void error(Context ctx, int status, String message) {
		ctx.status(status).json(Map.of("error", message == null ? "Unknown error" : message));
	}
}
