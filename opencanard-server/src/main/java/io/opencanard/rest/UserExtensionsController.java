package io.opencanard.rest;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.user.NotAllowedException;
import io.opencanard.user.NotFoundException;
import io.opencanard.user.Privileges;
import io.opencanard.user.UserConnections;
import io.opencanard.user.UserExtensions;

/**
 * The console's Extensions menu ({@code /api/extensions}): a user with the privilege
 * {@link Privileges#LOAD_EXTENSIONS} chooses which installed DuckDB extensions are loaded in its own database (#37).
 * See {@link UserExtensions}. Admins use the metadata database and Administration &gt; Extensions instead.
 */
public class UserExtensionsController {

	private static final Logger logger = LogManager.getLogger(UserExtensionsController.class);

	private final UserConnections userConnections;

	public UserExtensionsController(UserConnections userConnections) {
		this.userConnections = userConnections;
	}

	@OpenApi(path = "/api/extensions", methods = HttpMethod.GET, summary = "My DuckDB extensions",
			description = "The extensions installed on the server, as seen in the user's database: {extensions: [{name, "
					+ "description, version, builtIn, loaded, enabled}]}. 'enabled' ones are loaded on every connection. "
					+ "Requires the privilege LOAD_EXTENSIONS.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			responses = { @OpenApiResponse(status = "200", description = "The extensions"),
					@OpenApiResponse(status = "403", description = "No privilege LOAD_EXTENSIONS, or an admin") })
	public void list(Context ctx) {
		String login = ctx.attribute("username");
		if (!check(ctx, login)) {
			return;
		}
		try (Connection conn = userConnections.open(login)) {
			ctx.json(Map.of("extensions", userConnections.extensions().list(conn, login)));
		} catch (Exception e) {
			fail(ctx, "list", null, login, e);
		}
	}

	@OpenApi(path = "/api/extensions/{name}", methods = HttpMethod.PUT, summary = "Load an extension, now and always",
			description = "Loads the installed extension in the user's database and remembers it, so it is loaded on every "
					+ "connection from now on. Requires the privilege LOAD_EXTENSIONS.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true, description = "For example tpch") },
			responses = { @OpenApiResponse(status = "200", description = "The extension"),
					@OpenApiResponse(status = "400", description = "Built in, or DuckDB could not load it"),
					@OpenApiResponse(status = "403", description = "No privilege LOAD_EXTENSIONS, or an admin"),
					@OpenApiResponse(status = "404", description = "No installed extension has that name") })
	public void enable(Context ctx) {
		String login = ctx.attribute("username");
		String name = ctx.pathParam("name");
		if (!check(ctx, login)) {
			return;
		}
		UserExtensions ext = userConnections.extensions();
		try (Connection conn = userConnections.open(login)) {
			ext.enable(conn, login, name);
			ctx.json(ext.find(conn, login, name));
		} catch (Exception e) {
			fail(ctx, "load", name, login, e);
		}
	}

	@OpenApi(path = "/api/extensions/{name}", methods = HttpMethod.DELETE, summary = "Stop loading an extension",
			description = "The extension is no longer loaded in the user's database. DuckDB cannot unload it: it stays "
					+ "loaded until the database is next opened ('loaded' tells). Requires the privilege LOAD_EXTENSIONS.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "The extension"),
					@OpenApiResponse(status = "403", description = "No privilege LOAD_EXTENSIONS, or an admin"),
					@OpenApiResponse(status = "404", description = "No installed extension has that name") })
	public void disable(Context ctx) {
		String login = ctx.attribute("username");
		String name = ctx.pathParam("name");
		if (!check(ctx, login)) {
			return;
		}
		UserExtensions ext = userConnections.extensions();
		try {
			ext.disable(login, name);
			try (Connection conn = userConnections.open(login)) {
				ctx.json(ext.find(conn, login, name));
			}
		} catch (Exception e) {
			fail(ctx, "unload", name, login, e);
		}
	}

	/** Answers 403 and returns false unless the login is a non-admin with the privilege. */
	private boolean check(Context ctx, String login) {
		try {
			if (userConnections.isAdmin(login)) {
				error(ctx, 403, "Admins use the metadata database: manage extensions in Administration › Extensions.");
				return false;
			}
			if (!userConnections.extensions().allowed(login)) {
				error(ctx, 403, "You need the privilege LOAD_EXTENSIONS to choose extensions. Ask an admin.");
				return false;
			}
			return true;
		} catch (Exception e) {
			logger.error("Cannot read the privileges of '{}'", login, e);
			error(ctx, 500, "Your privileges could not be read: " + e.getMessage());
			return false;
		}
	}

	private static void fail(Context ctx, String action, String name, String login, Exception e) {
		if (e instanceof NotFoundException) {
			error(ctx, 404, e.getMessage());
		} else if (e instanceof NotAllowedException) {
			error(ctx, 400, e.getMessage());
		} else if (e instanceof UserConnections.NoDatabaseException) {
			error(ctx, 403, e.getMessage());
		} else if (e instanceof java.sql.SQLException && name != null) {
			logger.warn("'{}' cannot {} {}: {}", login, action, name, e.getMessage());
			error(ctx, 400, "DuckDB could not " + action + " '" + name + "': " + e.getMessage());
		} else {
			logger.error("'{}' cannot {} extension {}", login, action, name, e);
			error(ctx, 500, e.getMessage());
		}
	}

	private static void error(Context ctx, int status, String message) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("title", message);
		body.put("status", status);
		ctx.status(status).json(body);
	}
}
